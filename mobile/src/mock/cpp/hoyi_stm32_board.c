#include "hoyi_stm32_board.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unicorn/unicorn.h>

/* STM32F103 High-Density memory map */
#define FLASH_BASE       0x08000000u
#define FLASH_SIZE       0x00080000u  /* 512 KB */
#define APP_DEFAULT_BASE 0x08005000u
#define SRAM_BASE        0x20000000u
#define SRAM_SIZE        0x00010000u  /* 64 KB */
#define PERIPH_BASE      0x40000000u
#define PERIPH_SIZE      0x00040000u  /* 256 KB */
#define BITBAND_BASE     0x42000000u
#define BITBAND_SIZE     0x00800000u  /* 8 MB covers 0x40000000..0x4003FFFF */
#define SCS_BASE         0xE0000000u
#define SCS_SIZE         0x00100000u
#define IRQ_RET_SENTINEL 0x0807F000u

/* Key peripheral register bases */
#define TIM2_BASE        0x40000000u
#define TIM3_BASE        0x40000400u
#define TIM4_BASE        0x40000800u
#define TIM5_BASE        0x40000C00u
#define TIM6_BASE        0x40001000u
#define TIM7_BASE        0x40001400u
#define RTC_BASE         0x40002800u
#define USART2_BASE      0x40004400u
#define BKP_BASE         0x40006C00u
#define PWR_BASE         0x40007000u
#define AFIO_BASE        0x40010000u
#define EXTI_BASE        0x40010400u
#define GPIOA_BASE       0x40010800u
#define GPIOB_BASE       0x40010C00u
#define GPIOC_BASE       0x40011000u
#define GPIOD_BASE       0x40011400u
#define GPIOE_BASE       0x40011800u
#define ADC1_BASE        0x40012400u
#define TIM1_BASE        0x40012C00u
#define DMA1_BASE        0x40020000u
#define RCC_BASE         0x40021000u
#define FLASH_REG_BASE   0x40022000u

/* Cortex-M3 SCS registers */
#define SYSTICK_CTRL     0xE000E010u
#define SYSTICK_LOAD     0xE000E014u
#define SYSTICK_VAL      0xE000E018u
#define SCB_VTOR         0xE000ED08u
#define SCB_AIRCR        0xE000ED0Cu

/* IRQ numbers (vector index = IRQ + 16) */
#define IRQ_USART2       38u  /* vec[54] */
#define IRQ_EXTI15_10    40u  /* vec[56] */
#define IRQ_TIM5         50u  /* vec[66] */
#define IRQ_TIM6         54u  /* vec[70] */
#define IRQ_TIM7         55u  /* vec[71] */

#define EEPROM_SIZE      8192u
#define RX_FIFO_SIZE     1024u
#define TX_FRAME_MAX     256u

/* 24C64 I2C slave connected to GPIOB PB6 (SCL) & PB5 (SDA) */
typedef enum {
    I2C_IDLE = 0,
    I2C_DEV_ADDR,
    I2C_ADDR_HI,
    I2C_ADDR_LO,
    I2C_WRITE_DATA,
    I2C_READ_DATA,
} i2c_state_t;

typedef struct {
    i2c_state_t state;
    uint8_t prev_scl;
    uint8_t prev_sda;
    uint8_t slave_sda; /* 1 = released/high, 0 = pulled low */
    uint8_t bit_idx;   /* 0..7 data bits, 8 = ACK phase */
    uint8_t shift;
    uint8_t dev_addr;
    uint16_t mem_addr;
    uint8_t cur_read_byte;
} eeprom_i2c_t;

struct hoyi_board {
    uc_engine *uc;
    hoyi_tx_frame_cb on_tx_frame;
    void *user_data;

    /* Core execution state saved between main-loop slices */
    uint32_t main_pc;
    uint32_t main_sp;
    uint32_t main_lr;
    uint32_t main_xpsr;
    uint32_t main_regs[13]; /* R0..R12 */
    uint32_t vtor;
    int in_irq;
    int faulted;
    char last_fault[160];

    /* Virtual time & RTC */
    uint64_t virtual_ms;
    uint32_t rtc_seconds;
    uint32_t rtc_ms_accum;

    /* Timer accumulators (ms) */
    uint32_t tim5_accum_ms;
    uint32_t tim6_accum_ms;
    uint32_t tim7_accum_ms;

    /* GPIO shadow registers (A=0..E=4) */
    uint32_t gpio_crl[5];
    uint32_t gpio_crh[5];
    uint32_t gpio_odr[5];
    uint32_t gpio_idr[5];

    /* 24C64 EEPROM */
    uint8_t eeprom[EEPROM_SIZE];
    eeprom_i2c_t i2c;

    /* USART2 RX/TX */
    uint8_t rx_fifo[RX_FIFO_SIZE];
    size_t rx_head;
    size_t rx_tail;
    uint8_t rx_current_byte;
    int rx_has_byte;
    uint8_t tx_frame[TX_FRAME_MAX];
    size_t tx_len;
    uint32_t usart2_cr1;
    uint32_t usart2_sr;

    /* DMA1 CH1 shadow registers */
    uint32_t dma_ccr;
    uint32_t dma_cndtr;
    uint32_t dma_cmar;

    /* Virtual plant physics */
    float brew_temp_c;
    float steam_temp_c;
    float brew_pressure_bar;
    float steam_pressure_bar;
    float flow_ml_s;
    float flow_pulse_accum;
    uint32_t adc_refresh_ms;
    int water_tank_ok; /* PC11 = 0 when tank has water, 1 when empty */
};

static uint32_t read_u32_le(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static uint32_t uc_r32(uc_engine *uc, uint32_t addr) {
    uint32_t v = 0;
    uc_mem_read(uc, addr, &v, 4);
    return v;
}

static void uc_w32(uc_engine *uc, uint32_t addr, uint32_t v) {
    uc_mem_write(uc, addr, &v, 4);
}

/* ---------------- Virtual 24C64 I2C EEPROM on GPIOB PB6(SCL) / PB5(SDA) ---------------- */

static void eeprom_i2c_init(eeprom_i2c_t *i2c) {
    memset(i2c, 0, sizeof(*i2c));
    i2c->state = I2C_IDLE;
    i2c->prev_scl = 1;
    i2c->prev_sda = 1;
    i2c->slave_sda = 1;
}

static void eeprom_i2c_step(hoyi_board_t *b, uint8_t scl, uint8_t sda_master, int sda_is_output) {
    eeprom_i2c_t *i2c = &b->i2c;
    /* Effective bus SDA line: open-drain wire-AND of master and slave */
    uint8_t sda = (sda_is_output ? sda_master : 1u) & i2c->slave_sda;

    /* Detect START / Repeated START: SCL high, SDA falling */
    if (i2c->prev_scl == 1 && scl == 1 && i2c->prev_sda == 1 && sda == 0) {
        i2c->state = I2C_DEV_ADDR;
        i2c->bit_idx = 0;
        i2c->shift = 0;
        i2c->slave_sda = 1;
        i2c->prev_scl = scl;
        i2c->prev_sda = sda;
        return;
    }
    /* Detect STOP: SCL high, SDA rising */
    if (i2c->prev_scl == 1 && scl == 1 && i2c->prev_sda == 0 && sda == 1) {
        i2c->state = I2C_IDLE;
        i2c->bit_idx = 0;
        i2c->slave_sda = 1;
        i2c->prev_scl = scl;
        i2c->prev_sda = sda;
        return;
    }

    /* SCL rising edge: sample master data / master ACK */
    if (i2c->prev_scl == 0 && scl == 1) {
        switch (i2c->state) {
            case I2C_DEV_ADDR:
            case I2C_ADDR_HI:
            case I2C_ADDR_LO:
            case I2C_WRITE_DATA:
                if (i2c->bit_idx < 8) {
                    i2c->shift = (uint8_t)((i2c->shift << 1) | (sda & 1u));
                    i2c->bit_idx++;
                } else {
                    /* 9th rising edge: master reads our ACK */
                    i2c->bit_idx = 9;
                }
                break;
            case I2C_READ_DATA:
                if (i2c->bit_idx < 8) {
                    i2c->bit_idx++;
                } else {
                    /* 9th rising edge: master sends ACK (0) or NACK (1) */
                    if (sda == 0) {
                        i2c->mem_addr = (uint16_t)((i2c->mem_addr + 1u) % EEPROM_SIZE);
                        i2c->cur_read_byte = b->eeprom[i2c->mem_addr];
                        i2c->bit_idx = 9; /* continue reading on next falling SCL */
                    } else {
                        i2c->state = I2C_IDLE;
                        i2c->bit_idx = 0;
                    }
                }
                break;
            case I2C_IDLE:
            default:
                break;
        }
    }

    /* SCL falling edge: drive slave ACK or slave read bits */
    if (i2c->prev_scl == 1 && scl == 0) {
        switch (i2c->state) {
            case I2C_DEV_ADDR:
                if (i2c->bit_idx == 8) {
                    i2c->dev_addr = i2c->shift;
                    /* AT24C16 device address: 1010 P2 P1 P0 R/W (0xA0..0xAF) */
                    i2c->slave_sda = ((i2c->dev_addr & 0xF0u) == 0xA0u) ? 0u : 1u;
                } else if (i2c->bit_idx == 9) {
                    i2c->bit_idx = 0;
                    i2c->shift = 0;
                    if ((i2c->dev_addr & 0xF0u) != 0xA0u) {
                        i2c->state = I2C_IDLE;
                        i2c->slave_sda = 1;
                    } else if (i2c->dev_addr & 1u) {
                        i2c->state = I2C_READ_DATA;
                        i2c->cur_read_byte = b->eeprom[i2c->mem_addr % EEPROM_SIZE];
                        i2c->slave_sda = (i2c->cur_read_byte >> 7) & 1u;
                    } else {
                        /* AT24C16: upper 3 bits of 11-bit address come from dev_addr[3:1] */
                        i2c->mem_addr = (uint16_t)(((i2c->dev_addr >> 1) & 0x07u) << 8);
                        i2c->state = I2C_ADDR_LO;
                        i2c->slave_sda = 1;
                    }
                }
                break;
            case I2C_ADDR_HI:
                /* Unused in AT24C16 mode */
                i2c->state = I2C_ADDR_LO;
                break;
            case I2C_ADDR_LO:
                if (i2c->bit_idx == 8) {
                    i2c->mem_addr = (uint16_t)((i2c->mem_addr & 0x0700u) | i2c->shift);
                    i2c->slave_sda = 0; /* ACK */
                } else if (i2c->bit_idx == 9) {
                    i2c->state = I2C_WRITE_DATA;
                    i2c->bit_idx = 0;
                    i2c->shift = 0;
                    i2c->slave_sda = 1;
                }
                break;
            case I2C_WRITE_DATA:
                if (i2c->bit_idx == 8) {
                    b->eeprom[i2c->mem_addr % EEPROM_SIZE] = i2c->shift;
                    i2c->mem_addr = (uint16_t)((i2c->mem_addr + 1u) % EEPROM_SIZE);
                    i2c->slave_sda = 0; /* ACK */
                } else if (i2c->bit_idx == 9) {
                    i2c->bit_idx = 0;
                    i2c->shift = 0;
                    i2c->slave_sda = 1;
                }
                break;
            case I2C_READ_DATA:
                if (i2c->bit_idx == 9) {
                    i2c->bit_idx = 0;
                    i2c->slave_sda = (i2c->cur_read_byte >> 7) & 1u;
                } else if (i2c->bit_idx < 8) {
                    i2c->slave_sda = (i2c->cur_read_byte >> (7 - i2c->bit_idx)) & 1u;
                } else {
                    /* Release SDA so master can drive ACK/NACK on 9th bit */
                    i2c->slave_sda = 1;
                }
                break;
            case I2C_IDLE:
            default:
                i2c->slave_sda = 1;
                break;
        }
    }

    /* Update effective bus state for next edge detection */
    uint8_t new_sda = (sda_is_output ? sda_master : 1u) & i2c->slave_sda;
    i2c->prev_scl = scl;
    i2c->prev_sda = new_sda;
}

static void refresh_adc_dma_force(hoyi_board_t *b, int force);

static void sync_gpio_idr(hoyi_board_t *b, int port) {
    uint32_t base = GPIOA_BASE + (uint32_t)port * 0x400u;
    uint32_t idr = 0;
    for (int pin = 0; pin < 16; pin++) {
        uint32_t cfg = (pin < 8) ? ((b->gpio_crl[port] >> (pin * 4)) & 0xFu)
                                 : ((b->gpio_crh[port] >> ((pin - 8) * 4)) & 0xFu);
        uint32_t mode = cfg & 3u;
        uint32_t bit = 0;
        if (mode != 0) {
            bit = (b->gpio_odr[port] >> pin) & 1u;
        } else {
            /* Input pin: pull-up/pull-down reflects ODR, floating defaults high */
            bit = ((cfg >> 2) == 2u) ? ((b->gpio_odr[port] >> pin) & 1u) : 1u;
        }
        if (port == 1 && pin == 5) {
            /* PB5 = 24C64 I2C SDA */
            bit = ((mode != 0) ? ((b->gpio_odr[1] >> 5) & 1u) : 1u) & b->i2c.slave_sda;
        }
        if (port == 1 && pin == 3) {
            /* PB3 = steam/hot-water lever OFF microswitch (0 = OFF, PB4=steam, PD2=hot water) */
            bit = 0u;
        }
        if (port == 2 && pin == 11) {
            /* PC11 = water tank float switch (0 = tank full, 1 = empty) */
            bit = b->water_tank_ok ? 0u : 1u;
        }
        if (bit) idr |= (1u << pin);
    }
    b->gpio_idr[port] = idr;
    uc_w32(b->uc, base + 0x08u, idr);
}

/* ---------------- MMIO Read / Write Hooks ---------------- */

static void handle_periph_write(hoyi_board_t *b, uint32_t addr, uint32_t val) {
    /* GPIOA..GPIOE */
    if (addr >= GPIOA_BASE && addr < GPIOE_BASE + 0x400u) {
        int port = (int)((addr - GPIOA_BASE) / 0x400u);
        uint32_t off = (addr - GPIOA_BASE) & 0x3FFu;
        uint32_t base = GPIOA_BASE + (uint32_t)port * 0x400u;
        if (off == 0x00u) {
            b->gpio_crl[port] = val;
        } else if (off == 0x04u) {
            b->gpio_crh[port] = val;
        } else if (off == 0x0Cu) {
            b->gpio_odr[port] = val & 0xFFFFu;
        } else if (off == 0x10u) { /* BSRR */
            b->gpio_odr[port] |= (val & 0xFFFFu);
            b->gpio_odr[port] &= ~((val >> 16) & 0xFFFFu);
            uc_w32(b->uc, base + 0x0Cu, b->gpio_odr[port]);
        } else if (off == 0x14u) { /* BRR */
            b->gpio_odr[port] &= ~(val & 0xFFFFu);
            uc_w32(b->uc, base + 0x0Cu, b->gpio_odr[port]);
        }
        if (port == 1 && (off == 0x00u || off == 0x0Cu || off == 0x10u || off == 0x14u)) {
            int sda_out = (((b->gpio_crl[1] >> 20) & 3u) != 0);
            uint8_t sda_m = (uint8_t)((b->gpio_odr[1] >> 5) & 1u);
            uint8_t scl_m = (uint8_t)((b->gpio_odr[1] >> 6) & 1u);
            eeprom_i2c_step(b, scl_m, sda_m, sda_out);
        }
        sync_gpio_idr(b, port);
        return;
    }

    /* RCC: auto-set clock ready flags */
    if (addr == RCC_BASE + 0x00u) { /* CR */
        uint32_t r = val;
        if (r & (1u << 0)) r |= (1u << 1);   /* HSION -> HSIRDY */
        if (r & (1u << 16)) r |= (1u << 17); /* HSEON -> HSERDY */
        if (r & (1u << 24)) r |= (1u << 25); /* PLLON -> PLLRDY */
        uc_w32(b->uc, addr, r);
        return;
    }
    if (addr == RCC_BASE + 0x04u) { /* CFGR: mirror SW -> SWS */
        uint32_t sw = val & 3u;
        uint32_t r = (val & ~(3u << 2)) | (sw << 2);
        uc_w32(b->uc, addr, r);
        return;
    }
    if (addr == RCC_BASE + 0x20u) { /* BDCR: LSEON -> LSERDY */
        uint32_t r = val;
        if (r & 1u) r |= 2u;
        uc_w32(b->uc, addr, r);
        return;
    }
    if (addr == RCC_BASE + 0x24u) { /* CSR: LSION -> LSIRDY */
        uint32_t r = val;
        if (r & 1u) r |= 2u;
        uc_w32(b->uc, addr, r);
        return;
    }

    /* RTC */
    if (addr == RTC_BASE + 0x04u) { /* CRL: keep RTOFF (bit5) & RSF (bit3) set */
        uc_w32(b->uc, addr, val | 0x28u);
        return;
    }
    if (addr == RTC_BASE + 0x18u) { /* CNTH */
        b->rtc_seconds = (b->rtc_seconds & 0x0000FFFFu) | ((val & 0xFFFFu) << 16);
        return;
    }
    if (addr == RTC_BASE + 0x1Cu) { /* CNTL */
        b->rtc_seconds = (b->rtc_seconds & 0xFFFF0000u) | (val & 0xFFFFu);
        return;
    }

    /* USART2 */
    if (addr == USART2_BASE + 0x00u) { /* SR: clearing flags preserves TXE */
        b->usart2_sr = (b->usart2_sr & val) | 0x80u;
        if (b->rx_has_byte) b->usart2_sr |= 0x20u;
        uc_w32(b->uc, addr, b->usart2_sr);
        return;
    }
    if (addr == USART2_BASE + 0x04u) { /* DR: firmware transmits a byte */
        if (b->tx_len < TX_FRAME_MAX) {
            b->tx_frame[b->tx_len++] = (uint8_t)(val & 0xFFu);
        }
        /* Instantaneous TX completion */
        b->usart2_sr |= 0xC0u; /* TXE | TC */
        uc_w32(b->uc, USART2_BASE + 0x00u, b->usart2_sr);
        return;
    }
    if (addr == USART2_BASE + 0x0Cu) { /* CR1 */
        b->usart2_cr1 = val;
        return;
    }

    /* ADC1 CR2: auto-clear CAL & RSTCAL bits so calibration loops finish immediately */
    if (addr == ADC1_BASE + 0x08u) {
        uint32_t r = val & ~((1u << 2) | (1u << 3));
        uc_w32(b->uc, addr, r);
        return;
    }

    /* DMA1 CH1 shadow registers: populate circular ADC buffer as soon as configured */
    if (addr == DMA1_BASE + 0x08u) {
        b->dma_ccr = val;
        if (val & 1u) refresh_adc_dma_force(b, 1);
        return;
    }
    if (addr == DMA1_BASE + 0x0Cu) {
        b->dma_cndtr = val;
        if (b->dma_ccr & 1u) refresh_adc_dma_force(b, 1);
        return;
    }
    if (addr == DMA1_BASE + 0x14u) {
        b->dma_cmar = val;
        if (b->dma_ccr & 1u) refresh_adc_dma_force(b, 1);
        return;
    }

    /* SCB VTOR */
    if (addr == SCB_VTOR) {
        b->vtor = val & ~0x7Fu;
        return;
    }
}

static void on_mem_write(uc_engine *uc, uc_mem_type type, uint64_t addr,
                         int size, int64_t value, void *user_data) {
    (void)type; (void)size;
    hoyi_board_t *b = (hoyi_board_t *)user_data;
    uint32_t a = (uint32_t)addr;

    /* Peripheral bit-band alias: 0x42000000..0x427FFFFF */
    if (a >= BITBAND_BASE && a < BITBAND_BASE + BITBAND_SIZE) {
        uint32_t off = a - BITBAND_BASE;
        uint32_t reg_addr = PERIPH_BASE + ((off >> 5) & ~3u);
        uint32_t bit = (off >> 2) & 31u;
        uint32_t cur = uc_r32(uc, reg_addr);
        if (value & 1) cur |= (1u << bit);
        else cur &= ~(1u << bit);
        uc_w32(uc, reg_addr, cur);
        handle_periph_write(b, reg_addr, cur);
        return;
    }

    /* Direct peripheral or SCS write */
    if ((a >= PERIPH_BASE && a < PERIPH_BASE + PERIPH_SIZE) || a == SCB_VTOR) {
        /* For 16-bit/8-bit writes, read full aligned 32-bit word after write?
         * Unicorn runs UC_HOOK_MEM_WRITE BEFORE updating memory, so reconstruct value. */
        uint32_t aligned = a & ~3u;
        uint32_t full = (uint32_t)value;
        if (size < 4) {
            uint32_t cur = uc_r32(uc, aligned);
            uint32_t shift = (a & 3u) * 8u;
            uint32_t mask = (size == 1) ? 0xFFu : 0xFFFFu;
            full = (cur & ~(mask << shift)) | (((uint32_t)value & mask) << shift);
        }
        /* For registers whose write side-effects must persist AFTER Unicorn writes raw value,
         * handle_periph_write updates them; note for BSRR/BRR/RCC/RTC we also intercept reads. */
        handle_periph_write(b, aligned, full);
    }
}

static void on_mem_read(uc_engine *uc, uc_mem_type type, uint64_t addr,
                        int size, int64_t value, void *user_data) {
    (void)type; (void)size; (void)value;
    hoyi_board_t *b = (hoyi_board_t *)user_data;
    uint32_t a = (uint32_t)addr;

    /* Bit-band read alias */
    if (a >= BITBAND_BASE && a < BITBAND_BASE + BITBAND_SIZE) {
        uint32_t off = a - BITBAND_BASE;
        uint32_t reg_addr = PERIPH_BASE + ((off >> 5) & ~3u);
        uint32_t bit = (off >> 2) & 31u;
        if (reg_addr >= GPIOA_BASE && reg_addr < GPIOE_BASE + 0x400u &&
            ((reg_addr - GPIOA_BASE) & 0x3FFu) == 0x08u) {
            int port = (int)((reg_addr - GPIOA_BASE) / 0x400u);
            sync_gpio_idr(b, port);
        }
        uint32_t cur = uc_r32(uc, reg_addr);
        uint32_t bit_val = (cur >> bit) & 1u;
        uc_w32(uc, a, bit_val);
        return;
    }

    /* SysTick CTRL: if enabled, immediately signal COUNTFLAG (bit 16) */
    if (a == SYSTICK_CTRL) {
        uint32_t ctrl = uc_r32(uc, SYSTICK_CTRL);
        if (ctrl & 1u) {
            uc_w32(uc, SYSTICK_CTRL, ctrl | (1u << 16));
        }
        return;
    }

    /* RCC ready bits (ensure always ready even after Unicorn raw write) */
    if (a == RCC_BASE + 0x00u) {
        uint32_t cr = uc_r32(uc, a);
        if (cr & (1u << 0)) cr |= (1u << 1);
        if (cr & (1u << 16)) cr |= (1u << 17);
        if (cr & (1u << 24)) cr |= (1u << 25);
        uc_w32(uc, a, cr);
        return;
    }
    if (a == RCC_BASE + 0x04u) {
        uint32_t cfgr = uc_r32(uc, a);
        uint32_t sw = cfgr & 3u;
        uc_w32(uc, a, (cfgr & ~(3u << 2)) | (sw << 2));
        return;
    }
    if (a == RCC_BASE + 0x20u) {
        uint32_t bdcr = uc_r32(uc, a);
        if (bdcr & 1u) bdcr |= 2u;
        uc_w32(uc, a, bdcr);
        return;
    }
    if (a == RCC_BASE + 0x24u) {
        uint32_t csr = uc_r32(uc, a);
        if (csr & 1u) csr |= 2u;
        uc_w32(uc, a, csr);
        return;
    }

    /* FLASH SR: always EOP, never BSY */
    if (a == FLASH_REG_BASE + 0x0Cu) {
        uc_w32(uc, a, 0x00000020u);
        return;
    }

    /* RTC CRL / CNTH / CNTL */
    if (a == RTC_BASE + 0x04u) {
        uint32_t crl = uc_r32(uc, a);
        uc_w32(uc, a, crl | 0x28u);
        return;
    }
    if (a == RTC_BASE + 0x18u) {
        uc_w32(uc, a, (b->rtc_seconds >> 16) & 0xFFFFu);
        return;
    }
    if (a == RTC_BASE + 0x1Cu) {
        uc_w32(uc, a, b->rtc_seconds & 0xFFFFu);
        return;
    }

    /* ADC1 CR2 & SR */
    if (a == ADC1_BASE + 0x00u) {
        uc_w32(uc, a, 0x00000002u); /* EOC */
        return;
    }
    if (a == ADC1_BASE + 0x08u) {
        uint32_t cr2 = uc_r32(uc, a);
        uc_w32(uc, a, cr2 & ~((1u << 2) | (1u << 3)));
        return;
    }

    /* USART2 SR / DR */
    if (a == USART2_BASE + 0x00u) {
        uint32_t sr = b->usart2_sr | 0x80u; /* TXE always ready */
        if (b->rx_has_byte) sr |= 0x20u;
        else sr &= ~0x20u;
        b->usart2_sr = sr;
        uc_w32(uc, a, sr);
        return;
    }
    if (a == USART2_BASE + 0x04u) {
        uint32_t v = b->rx_current_byte;
        b->rx_has_byte = 0;
        b->usart2_sr &= ~0x20u;
        uc_w32(uc, USART2_BASE + 0x00u, b->usart2_sr);
        uc_w32(uc, a, v);
        return;
    }

    /* GPIO IDR */
    if (a >= GPIOA_BASE && a < GPIOE_BASE + 0x400u &&
        ((a - GPIOA_BASE) & 0x3FFu) == 0x08u) {
        int port = (int)((a - GPIOA_BASE) / 0x400u);
        sync_gpio_idr(b, port);
        return;
    }
}

static bool on_unmapped(uc_engine *uc, uc_mem_type type, uint64_t addr,
                        int size, int64_t value, void *user_data) {
    hoyi_board_t *b = (hoyi_board_t *)user_data;
    uint32_t pc = 0;
    uc_reg_read(uc, UC_ARM_REG_PC, &pc);
    snprintf(b->last_fault, sizeof(b->last_fault),
             "unmapped access type=%d addr=0x%08llX size=%d val=0x%llX pc=0x%08X",
             (int)type, (unsigned long long)addr, size, (unsigned long long)value, pc);
    b->faulted = 1;
    return false;
}

/* ---------------- Virtual Plant (Physics -> ADC1 DMA + EXTI12 Flow Pulses) ---------------- */

static uint16_t temp_c_to_adc(float temp_c) {
    if (temp_c < 0.0f) temp_c = 0.0f;
    if (temp_c > 150.0f) temp_c = 150.0f;
    /* Standard 10k B=4000 NTC thermistor with 2.5V divider & 2.5V 12-bit ADC reference */
    float tk = temp_c + 273.15f;
    float r_ohm = 10000.0f * expf(4000.0f * (1.0f / tk - 1.0f / 298.15f));
    float ratio = r_ohm / 1000.0f;
    float volts = 2.5f * ratio / (1.0f + ratio);
    float counts = (volts / 2.5f) * 4096.0f;
    if (counts < 150.0f) counts = 150.0f;
    if (counts > 4000.0f) counts = 4000.0f;
    return (uint16_t)(counts + 0.5f);
}

static uint16_t pressure_bar_to_adc(float bar, float max_bar) {
    /* 0.5V..4.5V sensor divided by 2 at ADC input (0.25V..2.25V, 2.5V Vref) */
    if (bar < 0.0f) bar = 0.0f;
    if (bar > max_bar) bar = max_bar;
    float volts = 0.25f + (bar / max_bar) * 2.0f;
    float counts = (volts / 2.5f) * 4096.0f;
    if (counts < 0.0f) counts = 0.0f;
    if (counts > 4095.0f) counts = 4095.0f;
    return (uint16_t)(counts + 0.5f);
}

static void refresh_adc_dma_force(hoyi_board_t *b, int force) {
    if (!force && (b->dma_ccr & 1u) == 0) return;
    uint32_t cmar = b->dma_cmar;
    uint32_t cndtr = b->dma_cndtr;
    if (cmar < SRAM_BASE || cmar >= SRAM_BASE + SRAM_SIZE) return;
    if (cndtr == 0 || cndtr > 1024u) return;
    if (cmar + cndtr * 2u > SRAM_BASE + SRAM_SIZE) return;

    uint16_t ch[6];
    ch[0] = temp_c_to_adc(b->steam_temp_c);
    ch[1] = temp_c_to_adc(b->brew_temp_c);
    ch[2] = pressure_bar_to_adc(b->brew_pressure_bar, 16.0f);
    ch[3] = pressure_bar_to_adc(b->steam_pressure_bar, 6.0f);
    ch[4] = 2048u;
    ch[5] = 2048u;

    uint16_t buf[1024];
    for (uint32_t i = 0; i < cndtr; i++) {
        buf[i] = ch[i % 6u];
    }
    uc_mem_write(b->uc, cmar, buf, cndtr * 2u);
}

static void refresh_adc_dma(hoyi_board_t *b) {
    refresh_adc_dma_force(b, 0);
}

static void step_virtual_plant(hoyi_board_t *b, float dt_s) {
    /* Read TIM1 heater PWM (CCER=0x33 -> inverted PWM, active duty = 1 - CCR/ARR when enabled) */
    uint32_t tim1_cr1 = uc_r32(b->uc, TIM1_BASE + 0x00u);
    uint32_t tim1_arr = uc_r32(b->uc, TIM1_BASE + 0x2Cu);
    float brew_duty = 0.0f;
    float steam_duty = 0.0f;
    if ((tim1_cr1 & 1u) && tim1_arr > 0) {
        uint32_t ccr1 = uc_r32(b->uc, TIM1_BASE + 0x34u);
        uint32_t ccr2 = uc_r32(b->uc, TIM1_BASE + 0x38u);
        uint32_t ccer = uc_r32(b->uc, TIM1_BASE + 0x20u);
        float d1 = (float)ccr1 / (float)tim1_arr;
        float d2 = (float)ccr2 / (float)tim1_arr;
        if (d1 > 1.0f) d1 = 1.0f;
        if (d2 > 1.0f) d2 = 1.0f;
        /* Firmware computes CCR = duty_pct * 4114 / 100: CCR1 = brew, CCR2 = steam */
        if (ccer & 0x01u) brew_duty = d1;
        if (ccer & 0x10u) steam_duty = d2;
    }

    /* Simple first-order thermal dynamics: channel 1 = brew, channel 2 = steam */
    const float ambient_c = 25.0f;
    b->brew_temp_c += (brew_duty * 1.2f - (b->brew_temp_c - ambient_c) * 0.0020f) * dt_s;
    b->steam_temp_c += (steam_duty * 1.5f - (b->steam_temp_c - ambient_c) * 0.0018f) * dt_s;
    if (b->brew_temp_c < 20.0f) b->brew_temp_c = 20.0f;
    if (b->brew_temp_c > 101.0f) b->brew_temp_c = 101.0f;
    if (b->steam_temp_c < 20.0f) b->steam_temp_c = 20.0f;
    if (b->steam_temp_c > 132.0f) b->steam_temp_c = 132.0f;

    /* Read TIM3 pump PWM (CH3 = CCR3 @ +0x3C) */
    uint32_t tim3_cr1 = uc_r32(b->uc, TIM3_BASE + 0x00u);
    uint32_t tim3_arr = uc_r32(b->uc, TIM3_BASE + 0x2Cu);
    float pump_duty = 0.0f;
    if ((tim3_cr1 & 1u) && tim3_arr > 0) {
        uint32_t ccr3 = uc_r32(b->uc, TIM3_BASE + 0x3Cu);
        uint32_t ccer = uc_r32(b->uc, TIM3_BASE + 0x20u);
        if (ccer & 0x0100u) {
            float d = (float)ccr3 / (float)tim3_arr;
            if (d > 1.0f) d = 1.0f;
            pump_duty = d;
        }
    }

    float target_p = pump_duty * 9.0f;
    b->brew_pressure_bar += (target_p - b->brew_pressure_bar) * fminf(1.0f, dt_s * 5.0f);
    b->steam_pressure_bar = fmaxf(0.0f, (b->steam_temp_c - 100.0f) * 0.055f);
    b->flow_ml_s = pump_duty * 3.5f;
    /* Stock calibration ~0.043 ml/pulse -> ~23.25 pulses/ml */
    b->flow_pulse_accum += b->flow_ml_s * 23.25f * dt_s;
}

/* ---------------- Context Save/Restore & Vector-Table IRQ Dispatch ---------------- */

static const int REG_IDS[13] = {
    UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2, UC_ARM_REG_R3,
    UC_ARM_REG_R4, UC_ARM_REG_R5, UC_ARM_REG_R6, UC_ARM_REG_R7,
    UC_ARM_REG_R8, UC_ARM_REG_R9, UC_ARM_REG_R10, UC_ARM_REG_R11, UC_ARM_REG_R12
};

static void save_main_ctx(hoyi_board_t *b) {
    for (int i = 0; i < 13; i++) uc_reg_read(b->uc, REG_IDS[i], &b->main_regs[i]);
    uc_reg_read(b->uc, UC_ARM_REG_SP, &b->main_sp);
    uc_reg_read(b->uc, UC_ARM_REG_LR, &b->main_lr);
    uc_reg_read(b->uc, UC_ARM_REG_PC, &b->main_pc);
    uc_reg_read(b->uc, UC_ARM_REG_CPSR, &b->main_xpsr);
}

static void restore_main_ctx(hoyi_board_t *b) {
    for (int i = 0; i < 13; i++) uc_reg_write(b->uc, REG_IDS[i], &b->main_regs[i]);
    uc_reg_write(b->uc, UC_ARM_REG_SP, &b->main_sp);
    uc_reg_write(b->uc, UC_ARM_REG_LR, &b->main_lr);
    uc_reg_write(b->uc, UC_ARM_REG_CPSR, &b->main_xpsr);
}

static int invoke_irq(hoyi_board_t *b, uint32_t irq_num, uint32_t budget) {
    uint32_t vec_addr = b->vtor + (irq_num + 16u) * 4u;
    uint32_t handler = uc_r32(b->uc, vec_addr);
    if ((handler & ~1u) < FLASH_BASE || (handler & ~1u) >= FLASH_BASE + FLASH_SIZE) {
        return 0;
    }
    b->in_irq = 1;
    /* Run ISR on a separate high stack area so main stack is untouched */
    uint32_t irq_sp = SRAM_BASE + SRAM_SIZE - 0x400u;
    uint32_t irq_lr = IRQ_RET_SENTINEL | 1u;
    uint32_t cpsr = 0x01000000u; /* Thumb bit set */
    uc_reg_write(b->uc, UC_ARM_REG_SP, &irq_sp);
    uc_reg_write(b->uc, UC_ARM_REG_LR, &irq_lr);
    uc_reg_write(b->uc, UC_ARM_REG_CPSR, &cpsr);

    uc_err err = uc_emu_start(b->uc, handler | 1u, IRQ_RET_SENTINEL, 0, budget);
    b->in_irq = 0;
    if (err != UC_ERR_OK) {
        uint32_t pc = 0;
        uc_reg_read(b->uc, UC_ARM_REG_PC, &pc);
        snprintf(b->last_fault, sizeof(b->last_fault),
                 "IRQ %u failed: %s at pc=0x%08X", irq_num, uc_strerror(err), pc);
        b->faulted = 1;
        return -1;
    }
    return 0;
}

static void flush_usart2_tx(hoyi_board_t *b) {
    /* Pump USART2_IRQHandler while TXEIE (bit 7) or TCIE (bit 6) is enabled */
    for (int guard = 0; guard < 128; guard++) {
        uint32_t cr1 = uc_r32(b->uc, USART2_BASE + 0x0Cu);
        b->usart2_cr1 = cr1;
        int want_txe = (cr1 & 0x80u) != 0;
        int want_tc = (cr1 & 0x40u) != 0;
        if (!want_txe && !want_tc) break;

        if (want_txe) b->usart2_sr |= 0x80u;
        if (want_tc) b->usart2_sr |= 0x40u;
        uc_w32(b->uc, USART2_BASE + 0x00u, b->usart2_sr);

        if (invoke_irq(b, IRQ_USART2, 20000) != 0) break;

        uint32_t cr1_after = uc_r32(b->uc, USART2_BASE + 0x0Cu);
        if ((cr1_after & 0xC0u) == 0 && b->tx_len > 0) {
            if (b->on_tx_frame) {
                b->on_tx_frame(b->tx_frame, b->tx_len, b->user_data);
            }
            b->tx_len = 0;
        }
    }
    /* Fallback if firmware wrote DR directly without TCIE */
    if (b->tx_len > 0 && (uc_r32(b->uc, USART2_BASE + 0x0Cu) & 0xC0u) == 0) {
        if (b->on_tx_frame) {
            b->on_tx_frame(b->tx_frame, b->tx_len, b->user_data);
        }
        b->tx_len = 0;
    }
}

static void deliver_usart2_rx(hoyi_board_t *b) {
    uint32_t cr1 = uc_r32(b->uc, USART2_BASE + 0x0Cu);
    if ((cr1 & 0x20u) == 0) return; /* RXNEIE not enabled */
    while (b->rx_tail != b->rx_head) {
        b->rx_current_byte = b->rx_fifo[b->rx_tail];
        b->rx_tail = (b->rx_tail + 1u) % RX_FIFO_SIZE;
        b->rx_has_byte = 1;
        b->usart2_sr |= 0x20u;
        uc_w32(b->uc, USART2_BASE + 0x00u, b->usart2_sr);
        if (invoke_irq(b, IRQ_USART2, 20000) != 0) break;
    }
}

static uint32_t timer_period_ms(uc_engine *uc, uint32_t tim_base) {
    uint32_t psc = uc_r32(uc, tim_base + 0x28u) & 0xFFFFu;
    uint32_t arr = uc_r32(uc, tim_base + 0x2Cu) & 0xFFFFu;
    uint64_t ticks = (uint64_t)(psc + 1u) * (uint64_t)(arr + 1u);
    uint64_t ms = (ticks + 36000u) / 72000u; /* 72 MHz clock */
    return (ms < 1u) ? 1u : (uint32_t)ms;
}

static void tick_timer(hoyi_board_t *b, uint32_t tim_base, uint32_t irq_num, uint32_t *accum) {
    uint32_t cr1 = uc_r32(b->uc, tim_base + 0x00u);
    uint32_t dier = uc_r32(b->uc, tim_base + 0x0Cu);
    if ((cr1 & 1u) == 0 || (dier & 1u) == 0) {
        *accum = 0;
        return;
    }
    (*accum)++;
    uint32_t period = timer_period_ms(b->uc, tim_base);
    if (*accum >= period) {
        *accum = 0;
        uint32_t sr = uc_r32(b->uc, tim_base + 0x10u);
        uc_w32(b->uc, tim_base + 0x10u, sr | 1u);
        invoke_irq(b, irq_num, 50000);
    }
}

/* ---------------- Public API ---------------- */

hoyi_board_t *hoyi_board_create(const uint8_t *firmware, size_t firmware_len,
                                const hoyi_board_config_t *cfg,
                                char *err_buf, size_t err_buf_len) {
    if (!firmware || firmware_len < 0x140u) {
        if (err_buf) snprintf(err_buf, err_buf_len, "Firmware image too small");
        return NULL;
    }

    hoyi_board_t *b = (hoyi_board_t *)calloc(1, sizeof(*b));
    if (!b) return NULL;

    if (cfg) {
        b->on_tx_frame = cfg->on_tx_frame;
        b->user_data = cfg->user_data;
        b->brew_temp_c = (cfg->initial_brew_temp_c > 0.0f) ? cfg->initial_brew_temp_c : 93.0f;
        b->steam_temp_c = (cfg->initial_steam_temp_c > 0.0f) ? cfg->initial_steam_temp_c : 125.0f;
        b->rtc_seconds = cfg->initial_unix_time ? cfg->initial_unix_time : 1765245600u;
    } else {
        b->brew_temp_c = 93.0f;
        b->steam_temp_c = 125.0f;
        b->rtc_seconds = 1765245600u;
    }

    b->water_tank_ok = 1;
    memset(b->eeprom, 0xFF, sizeof(b->eeprom));
    if (cfg && cfg->initial_eeprom && cfg->initial_eeprom_len > 0) {
        size_t n = cfg->initial_eeprom_len < EEPROM_SIZE ? cfg->initial_eeprom_len : EEPROM_SIZE;
        memcpy(b->eeprom, cfg->initial_eeprom, n);
    }
    eeprom_i2c_init(&b->i2c);

    uc_err err = uc_open(UC_ARCH_ARM, (uc_mode)(UC_MODE_THUMB | UC_MODE_MCLASS), &b->uc);
    if (err != UC_ERR_OK) {
        if (err_buf) snprintf(err_buf, err_buf_len, "uc_open failed: %s", uc_strerror(err));
        free(b);
        return NULL;
    }

    if ((err = uc_mem_map(b->uc, FLASH_BASE, FLASH_SIZE, UC_PROT_ALL)) != UC_ERR_OK ||
        (err = uc_mem_map(b->uc, SRAM_BASE, SRAM_SIZE, UC_PROT_ALL)) != UC_ERR_OK ||
        (err = uc_mem_map(b->uc, PERIPH_BASE, PERIPH_SIZE, UC_PROT_ALL)) != UC_ERR_OK ||
        (err = uc_mem_map(b->uc, BITBAND_BASE, BITBAND_SIZE, UC_PROT_ALL)) != UC_ERR_OK ||
        (err = uc_mem_map(b->uc, SCS_BASE, SCS_SIZE, UC_PROT_ALL)) != UC_ERR_OK) {
        if (err_buf) snprintf(err_buf, err_buf_len, "uc_mem_map failed: %s", uc_strerror(err));
        uc_close(b->uc);
        free(b);
        return NULL;
    }

    /* Fill Flash with 0xFF like erased NOR flash */
    uint8_t *ff = (uint8_t *)malloc(FLASH_SIZE);
    if (ff) {
        memset(ff, 0xFF, FLASH_SIZE);
        uc_mem_write(b->uc, FLASH_BASE, ff, FLASH_SIZE);
        free(ff);
    }

    /* Determine whether image is linked at 0x08005000 (OTA app image) or 0x08000000 (full flash) */
    uint32_t reset_vec = read_u32_le(firmware + 4);
    uint32_t load_base = (reset_vec >= APP_DEFAULT_BASE) ? APP_DEFAULT_BASE : FLASH_BASE;
    if (load_base + firmware_len > FLASH_BASE + FLASH_SIZE) {
        if (err_buf) snprintf(err_buf, err_buf_len, "Firmware exceeds 512 KB flash");
        uc_close(b->uc);
        free(b);
        return NULL;
    }
    uc_mem_write(b->uc, load_base, firmware, firmware_len);

    /* If OTA app image embeds a bootloader (at 0xD89C on 1.1.4 or 0xD8E4 on 1.1.5),
     * place that bootloader at 0x08000000 just like a real flashed STM32F103,
     * so startup's byte-by-byte bootloader comparison matches and skips flash erase. */
    if (load_base == APP_DEFAULT_BASE) {
        static const uint32_t cand_off[2] = {0xD89Cu, 0xD8E4u};
        for (int ci = 0; ci < 2; ci++) {
            uint32_t loff = cand_off[ci];
            if (loff + 8u <= firmware_len) {
                uint32_t loader_sp = read_u32_le(firmware + loff);
                uint32_t loader_reset = read_u32_le(firmware + loff + 4u);
                if (loader_sp >= SRAM_BASE && loader_sp <= SRAM_BASE + SRAM_SIZE &&
                    loader_reset >= FLASH_BASE && loader_reset < APP_DEFAULT_BASE) {
                    size_t avail = firmware_len - loff;
                    if (avail > 0x5000u) avail = 0x5000u;
                    uc_mem_write(b->uc, FLASH_BASE, firmware + loff, avail);
                    break;
                }
            }
        }
    }

    /* Reset-state hardware defaults */
    uc_w32(b->uc, RCC_BASE + 0x00u, 0x03020003u);      /* HSI/HSE/PLL ready */
    uc_w32(b->uc, RCC_BASE + 0x04u, 0x00000008u);      /* PLL active */
    uc_w32(b->uc, FLASH_REG_BASE + 0x0Cu, 0x00000020u);/* FLASH EOP */
    uc_w32(b->uc, RTC_BASE + 0x04u, 0x00000028u);      /* RTC RTOFF | RSF */
    b->usart2_sr = 0x000000C0u;                         /* TXE | TC */
    uc_w32(b->uc, USART2_BASE + 0x00u, b->usart2_sr);
    b->vtor = load_base;
    uc_w32(b->uc, SCB_VTOR, b->vtor);

    for (int p = 0; p < 5; p++) {
        b->gpio_crl[p] = 0x44444444u;
        b->gpio_crh[p] = 0x44444444u;
        b->gpio_odr[p] = 0x0000FFFFu;
        sync_gpio_idr(b, p);
    }

    /* Install MMIO + Bit-band + SCS hooks */
    uc_hook h1 = 0, h2 = 0, h3 = 0, h4 = 0, h5 = 0;
    uc_hook_add(b->uc, &h1, UC_HOOK_MEM_WRITE, (void *)on_mem_write, b,
                PERIPH_BASE, PERIPH_BASE + PERIPH_SIZE - 1);
    uc_hook_add(b->uc, &h2, UC_HOOK_MEM_WRITE, (void *)on_mem_write, b,
                BITBAND_BASE, BITBAND_BASE + BITBAND_SIZE - 1);
    uc_hook_add(b->uc, &h3, UC_HOOK_MEM_WRITE, (void *)on_mem_write, b,
                SCB_VTOR, SCB_VTOR + 4);
    uc_hook_add(b->uc, &h4, UC_HOOK_MEM_READ, (void *)on_mem_read, b,
                PERIPH_BASE, BITBAND_BASE + BITBAND_SIZE - 1);
    uc_hook_add(b->uc, &h5, UC_HOOK_MEM_READ, (void *)on_mem_read, b,
                SYSTICK_CTRL, SYSTICK_CTRL + 4);
    uc_hook h6 = 0;
    uc_hook_add(b->uc, &h6, UC_HOOK_MEM_UNMAPPED, (void *)on_unmapped, b, 1, 0);

    /* Boot from vector table SP & Reset_Handler */
    b->main_sp = read_u32_le(firmware + 0);
    b->main_pc = reset_vec | 1u;
    b->main_lr = 0xFFFFFFFFu;
    b->main_xpsr = 0x01000000u;

    restore_main_ctx(b);
    /* Run startup + SystemInit + C runtime + main() peripheral init into main loop */
    err = uc_emu_start(b->uc, b->main_pc, 0, 0, 4000000);
    if (err != UC_ERR_OK || b->faulted) {
        uint32_t pc = 0;
        uc_reg_read(b->uc, UC_ARM_REG_PC, &pc);
        if (err_buf) {
            snprintf(err_buf, err_buf_len, "Boot failed: %s (pc=0x%08X, %s)",
                     uc_strerror(err), pc, b->last_fault);
        }
        uc_close(b->uc);
        free(b);
        return NULL;
    }
    save_main_ctx(b);
    refresh_adc_dma(b);
    flush_usart2_tx(b);
    return b;
}

void hoyi_board_destroy(hoyi_board_t *board) {
    if (!board) return;
    if (board->uc) uc_close(board->uc);
    free(board);
}

int hoyi_board_feed_rx(hoyi_board_t *board, const uint8_t *data, size_t len) {
    if (!board || !data) return -1;
    for (size_t i = 0; i < len; i++) {
        size_t next = (board->rx_head + 1u) % RX_FIFO_SIZE;
        if (next == board->rx_tail) return -1; /* full */
        board->rx_fifo[board->rx_head] = data[i];
        board->rx_head = next;
    }
    return 0;
}

int hoyi_board_step_ms(hoyi_board_t *board, uint32_t delta_ms) {
    if (!board || board->faulted) return -1;

    for (uint32_t m = 0; m < delta_ms; m++) {
        board->virtual_ms++;
        board->rtc_ms_accum++;
        if (board->rtc_ms_accum >= 1000u) {
            board->rtc_ms_accum -= 1000u;
            board->rtc_seconds++;
        }

        /* 1. Deliver pending USART2 RX bytes */
        deliver_usart2_rx(board);

        /* 2. Tick timers (TIM6 1ms, TIM5 RX timeout, TIM7 flow window) */
        tick_timer(board, TIM6_BASE, IRQ_TIM6, &board->tim6_accum_ms);
        tick_timer(board, TIM5_BASE, IRQ_TIM5, &board->tim5_accum_ms);
        tick_timer(board, TIM7_BASE, IRQ_TIM7, &board->tim7_accum_ms);

        /* 3. Step virtual plant & trigger EXTI12 flowmeter pulses */
        step_virtual_plant(board, 0.001f);
        board->adc_refresh_ms++;
        if (board->adc_refresh_ms >= 5u) {
            board->adc_refresh_ms = 0;
            refresh_adc_dma(board);
        }
        if (board->flow_pulse_accum >= 1.0f) {
            uint32_t imr = uc_r32(board->uc, EXTI_BASE + 0x00u);
            while (board->flow_pulse_accum >= 1.0f) {
                board->flow_pulse_accum -= 1.0f;
                if (imr & (1u << 12)) {
                    uint32_t pr = uc_r32(board->uc, EXTI_BASE + 0x14u);
                    uc_w32(board->uc, EXTI_BASE + 0x14u, pr | (1u << 12));
                    invoke_irq(board, IRQ_EXTI15_10, 20000);
                }
            }
        }

        /* 4. Run one main-loop quantum (every 10 ms or immediately after RX/timer events) */
        if ((board->virtual_ms % 10u) == 0u || (board->usart2_cr1 & 0xC0u) != 0) {
            restore_main_ctx(board);
            uc_err err = uc_emu_start(board->uc, board->main_pc | 1u, 0, 0, 25000);
            if (err != UC_ERR_OK || board->faulted) {
                uint32_t pc = 0;
                uc_reg_read(board->uc, UC_ARM_REG_PC, &pc);
                snprintf(board->last_fault, sizeof(board->last_fault),
                         "main loop failed at %llums: %s (pc=0x%08X)",
                         (unsigned long long)board->virtual_ms, uc_strerror(err), pc);
                board->faulted = 1;
                return -1;
            }
            save_main_ctx(board);
            flush_usart2_tx(board);
        }

        if (board->faulted) return -1;
    }
    return 0;
}

size_t hoyi_board_read_eeprom(const hoyi_board_t *board, uint8_t *out, size_t max_len) {
    if (!board || !out) return 0;
    size_t n = max_len < EEPROM_SIZE ? max_len : EEPROM_SIZE;
    memcpy(out, board->eeprom, n);
    return n;
}

void hoyi_board_write_eeprom(hoyi_board_t *board, const uint8_t *data, size_t len) {
    if (!board || !data) return;
    size_t n = len < EEPROM_SIZE ? len : EEPROM_SIZE;
    memcpy(board->eeprom, data, n);
}

void hoyi_board_set_water_tank_ok(hoyi_board_t *board, int ok) {
    if (!board) return;
    board->water_tank_ok = ok ? 1 : 0;
    sync_gpio_idr(board, 2);
}

void hoyi_board_get_plant(const hoyi_board_t *board,
                          float *brew_temp_c, float *steam_temp_c,
                          float *brew_pressure_bar, float *flow_ml_s,
                          uint64_t *virtual_ms) {
    if (!board) return;
    if (brew_temp_c) *brew_temp_c = board->brew_temp_c;
    if (steam_temp_c) *steam_temp_c = board->steam_temp_c;
    if (brew_pressure_bar) *brew_pressure_bar = board->brew_pressure_bar;
    if (flow_ml_s) *flow_ml_s = board->flow_ml_s;
    if (virtual_ms) *virtual_ms = board->virtual_ms;
}
