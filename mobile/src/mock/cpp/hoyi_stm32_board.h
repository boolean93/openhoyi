#ifndef HOYI_STM32_BOARD_H
#define HOYI_STM32_BOARD_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct hoyi_board hoyi_board_t;

typedef void (*hoyi_tx_frame_cb)(const uint8_t *frame, size_t len, void *user_data);

typedef struct {
    hoyi_tx_frame_cb on_tx_frame;
    void *user_data;
    float initial_brew_temp_c;
    float initial_steam_temp_c;
    uint32_t initial_unix_time;
    const uint8_t *initial_eeprom;   /* optional; NULL -> all 0xFF (factory blank) */
    size_t initial_eeprom_len;
} hoyi_board_config_t;

/* Create and boot an STM32F103 virtual board from raw firmware bytes.
 * Supports both downloaded app images (linked at 0x08005000 with optional
 * embedded loader at offset 0xD89C) and full flash images (linked at 0x08000000).
 * Returns NULL on failure; optional err_buf receives diagnostic text.
 */
hoyi_board_t *hoyi_board_create(const uint8_t *firmware, size_t firmware_len,
                                const hoyi_board_config_t *cfg,
                                char *err_buf, size_t err_buf_len);

void hoyi_board_destroy(hoyi_board_t *board);

/* Feed raw bytes from the BLE UART bridge into USART2 RX. */
int hoyi_board_feed_rx(hoyi_board_t *board, const uint8_t *data, size_t len);

/* Advance virtual hardware time by delta_ms (1 ms granularity). */
int hoyi_board_step_ms(hoyi_board_t *board, uint32_t delta_ms);

/* Export / import the 8 KB virtual 24C64 EEPROM image. */
size_t hoyi_board_read_eeprom(const hoyi_board_t *board, uint8_t *out, size_t max_len);
void hoyi_board_write_eeprom(hoyi_board_t *board, const uint8_t *data, size_t len);

/* Toggle virtual water-tank float switch (PC11: 1 = tank full, 0 = tank empty -> C11). */
void hoyi_board_set_water_tank_ok(hoyi_board_t *board, int ok);

/* Read current simulated physical telemetry (for debug/inspection). */
void hoyi_board_get_plant(const hoyi_board_t *board,
                          float *brew_temp_c, float *steam_temp_c,
                          float *brew_pressure_bar, float *flow_ml_s,
                          uint64_t *virtual_ms);

#ifdef __cplusplus
}
#endif

#endif /* HOYI_STM32_BOARD_H */
