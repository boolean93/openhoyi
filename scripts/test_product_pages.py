"""Dependency-free regression checks for the ordinary-user product website."""
import hashlib
import json
import re
import struct
import unittest
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import unquote, urlsplit

ROOT = Path(__file__).resolve().parents[1]
SITE = ROOT / "site"
RELEASES = "https://github.com/boolean93/openhoyi/releases"
ISSUES = "https://github.com/boolean93/openhoyi/issues"
REPO = "https://github.com/boolean93/openhoyi"
PAGES = "https://boolean93.github.io/openhoyi/"
APP_SOURCE_SHA = "e5fa00909c641e5b1af3cc045203f2f8a1966853"
SCREEN_REVISION = "20261208"
SCREEN_REVISIONS = {
    "home": "20261208",
    "extraction": "20261208",
    "history": "20261208",
    "editor": "20261208",
    "bean-archive": "20261221",
    "bean-entry": "20261221",
}
SCREENS = ("home", "extraction", "history", "editor", "bean-archive", "bean-entry")
SCREEN_CAPTURE_DATES = {
    "home": "2026-12-08",
    "extraction": "2026-12-08",
    "history": "2026-12-08",
    "editor": "2026-12-08",
    "bean-archive": "2026-12-21",
    "bean-entry": "2026-12-21",
}


BEAN_MENU_REVISION = "20261225"
BEAN_MENU_ASSETS = {
    "studio-light.png": (2560, 1572),
    "oled-dark.png": (2560, 1572),
    "detail-overlay.png": (2560, 1572),
    "wallpaper-2beans.png": (2560, 1572),
    "phone-portrait.png": (1080, 1760),
}


class Page(HTMLParser):
    def __init__(self, text):
        super().__init__(convert_charrefs=True)
        self.ids, self.links, self.assets, self.tags = [], [], [], []
        self.feed(text)

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        self.tags.append((tag, attrs))
        if "id" in attrs:
            self.ids.append(attrs["id"])
        if tag == "a":
            self.links.append(attrs.get("href", ""))
        if tag in ("img", "script", "source"):
            self.assets.append(attrs.get("src", "") or attrs.get("srcset", ""))
        if tag == "link" and attrs.get("rel") != "canonical":
            self.assets.append(attrs.get("href", ""))

    def metas(self, key, value):
        return [a.get("content", "") for tag, a in self.tags
                if tag == "meta" and a.get(key) == value]

    def has(self, tag, attr, value):
        return any(t == tag and a.get(attr) == value for t, a in self.tags)


class ProductPagesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.html = (SITE / "index.html").read_text()
        cls.page = Page(cls.html)
        cls.css = (SITE / "styles.css").read_text()
        cls.js = (SITE / "product.js").read_text()
        cls.provenance = json.loads((SITE / "assets/screens/provenance.json").read_text())

    def section(self, value):
        return self.html.split(f'id="{value}"', 1)[1].split("</section>", 1)[0]

    @staticmethod
    def png_size(path):
        data = path.read_bytes()
        assert data[:8] == b"\x89PNG\r\n\x1a\n", path
        return struct.unpack(">II", data[16:24])

    def test_metadata_and_accessibility(self):
        self.assertIn(("html", {"lang": "zh-CN"}), self.page.tags)
        self.assertEqual(sum(tag == "h1" for tag, _ in self.page.tags), 1)
        self.assertTrue(any(tag == "link" and a.get("rel") == "canonical"
                            and a.get("href") == PAGES for tag, a in self.page.tags))
        for name in ("viewport", "description"):
            self.assertTrue(any(tag == "meta" and a.get("name") == name
                                and a.get("content") for tag, a in self.page.tags))
        self.assertNotIn("user-scalable=no", self.html)
        self.assertTrue(any(tag == "a" and a.get("class") == "skip-link"
                            for tag, a in self.page.tags))
        for tag, attrs in self.page.tags:
            if tag == "img":
                self.assertIn("alt", attrs)
                self.assertTrue(attrs.get("width") and attrs.get("height"), attrs)
            if tag == "button":
                self.assertEqual(attrs.get("type"), "button")
            if attrs.get("aria-labelledby"):
                for ref in attrs["aria-labelledby"].split():
                    self.assertIn(ref, self.page.ids)
        self.assertIn(":focus-visible", self.css)
        self.assertIn(".demo-chart-mobile .chart-tick { font-size: 14px; }", self.css)
        self.assertIn("prefers-reduced-motion", self.css)
        self.assertIn("forced-colors", self.css)

    def test_metadata_social_cards(self):
        self.assertEqual(self.page.metas("property", "og:url"), [PAGES])
        image = self.page.metas("property", "og:image")
        self.assertTrue(image and all(url.startswith(PAGES) for url in image), image)
        self.assertEqual(self.page.metas("name", "twitter:card"), ["summary_large_image"])
        alt = self.page.metas("property", "og:image:alt")
        self.assertTrue(alt and "模拟数据" in alt[0], alt)

    def test_internal_links_and_assets(self):
        self.assertEqual(len(self.page.ids), len(set(self.page.ids)))
        for href in self.page.links + self.page.assets:
            with self.subTest(href=href):
                self.assertTrue(href)
                url = urlsplit(href)
                if url.scheme or url.netloc:
                    self.assertEqual(url.scheme, "https")
                    self.assertEqual(url.netloc, "github.com")
                elif url.path:
                    asset = (SITE / unquote(url.path)).resolve()
                    self.assertTrue(asset.is_relative_to(SITE.resolve()))
                    self.assertTrue(asset.is_file())
                elif url.fragment:
                    self.assertIn(unquote(url.fragment), self.page.ids)

    def test_hero_and_core_features(self):
        hero = self.section("top")
        self.assertIn('class="hero-stage"', hero)
        self.assertIn("data-download-entry", hero)
        self.assertIn("data-view-image", hero)
        h1 = re.search(r"<h1[^>]*>(.*?)</h1>", self.html, re.S).group(1)
        self.assertIn("把 HOYI 的潜力", h1)
        self.assertIn("彻底放出来", h1)
        for text in ("开源免费 · Android 手机与平板 · GPL v2",
                     "下载 Android 测试版", "看看多了什么",
                     "Android 8.0+ · 蓝牙直连 · 独立开源 Alpha",
                     "本机平板模拟演示版截图", "非真机萃取或硬件验收",
                     "自动手冲", "粕谷哲十段萃", "一图扫码分享配方", "热敏小票打印曲线"):
            self.assertIn(text, hero)
        features = self.section("features")
        for title in ("意式之外，一键跑完自动手冲", "好配方，发张图就能分享",
                      "常用操作，都在手边", "好喝的一杯，印张小票留念",
                      "4 套主题，也支持你的照片壁纸", "连接、休眠和更新，也顺手做好了"):
            self.assertIn(title, features)
        for highlight in ("粕谷哲十段萃", "A1 黑白二维码卡片", "蓝牙热敏打印机", "APK 瘦身 38.7%"):
            self.assertIn(highlight, features)

    def test_today_bean_menu_section(self):
        menu = self.section("bean-menu")
        for text in (
            "今日豆单",
            "实体豆盒陈列",
            "零点单流程",
            "零库存后台感",
            "Studio 瓷白",
            "OLED 夜间",
            "详情与开冲",
            "照片壁纸双盒",
            "D+NN 圆点点阵",
            "最后一杯",
            "冲这一支 →",
            "拉动咖啡机物理拨杆自动切入实时萃取",
            "手机竖屏",
        ):
            self.assertIn(text, menu)
        views = [a.get("data-menu-view") for tag, a in self.page.tags
                 if tag == "button" and "data-menu-view" in a]
        self.assertEqual(views, ["light", "dark", "detail", "wallpaper"])
        view_buttons = [a for tag, a in self.page.tags
                        if tag == "button" and "data-menu-view" in a]
        self.assertTrue(all("hidden" in a for a in view_buttons))
        for view in views:
            self.assertIn(f'data-menu-panel="{view}"', menu)
        self.assertIn('href="#bean-menu"', self.html)
        menu_dir = SITE / "assets/bean-menu"
        on_disk = {p.name for p in menu_dir.glob("*.png")}
        self.assertEqual(on_disk, set(BEAN_MENU_ASSETS))
        for filename, expected_size in BEAN_MENU_ASSETS.items():
            with self.subTest(bean_menu_asset=filename):
                asset = menu_dir / filename
                self.assertEqual(self.png_size(asset), expected_size)
                ref = f"./assets/bean-menu/{filename}?v={BEAN_MENU_REVISION}"
                self.assertIn(ref, menu)
                self.assertIn(f'width="{expected_size[0]}" height="{expected_size[1]}"', menu)
        for forbidden_qa in (
            "QA-R3-Claim",
            "QA06b-LowStock10g",
            "老用户历史冲煮豆",
            "实余160g",
            "SharedPreferences",
            "View.GONE",
            "PR #350",
        ):
            self.assertNotIn(forbidden_qa, self.html)

    def test_bean_archive_and_beanshelf_sync_sections(self):
        beans = self.section("beans")
        for text in (
            "全新分区档案卡",
            "批次详情档案卡",
            "顶部主卡",
            "5×7 点阵 LED",
            "烘焙日 → 养豆 → 赏味期",
            "覆写烘焙日",
            "烘焙与定位",
            "6 档烘焙度 + Agtron 色值",
            "产地风土",
            "风味与品鉴心得",
            "1~5 星评分",
            "豆名 + 克重 + 烘焙日 + 风味",
            "3 组进阶精品档案手风琴默认折叠",
            "实时算克价与单杯成本",
            "未填字段与空模块卡 100% 自动隐身",
            "./assets/screens/bean-archive.png?v=20261221",
            "./assets/screens/bean-entry.png?v=20261221",
        ):
            self.assertIn(text, beans)
        self.assertEqual(beans.count('class="bean-shot-shell"'), 2)
        self.assertNotIn('class="editor-shell"', beans)

        sync = self.section("beanshelf-sync")
        for text in (
            "OpenHOYI × 豆仓 App",
            "局域网握手双向同步",
            "192.168.1.28:19731",
            "局域网 Server",
            "Client",
            "mDNS 自动发现",
            "6 位配对码确认",
            "IP:端口兜底",
            "同机回环直连",
            "离线优先",
            "数据 100% 留在本地",
            "在库与冷藏豆",
            "智能认领同名存量豆",
            "过滤在途与未解冻冷冻囤豆",
            "双向归档",
            "真实成杯（剔除冲洗与空放）",
            "自动扣减库存",
            "&gt;70mL 长萃与多段自动手冲",
            "退豆",
            "双向原子回滚",
            "品鉴笔记",
            "三档表情评分",
            "双端局域网握手流程示意",
        ):
            self.assertIn(text, sync)

        faq = self.section("faq")
        self.assertIn("和豆仓 App 双向同步需要注册账号或联网吗", faq)
        for dirty in ("MockDemo", "QA-", "196%", "方案 B", "方案B"):
            self.assertNotIn(dirty, self.html)
        for asset_path in sorted(SITE.rglob("*")):
            if asset_path.is_file() and asset_path.suffix in (".html", ".css", ".js"):
                text = asset_path.read_text(encoding="utf-8")
                self.assertNotIn("192.168.31.", text, str(asset_path))
                self.assertNotIn("19732", text, str(asset_path))
                self.assertNotIn("方案 B", text, str(asset_path))
                self.assertNotIn("方案B", text, str(asset_path))

    def test_connection_copy_keeps_limits_visible(self):
        for text in ("密码按台记住", "前台重连", "晚开机自动寻回",
                     "重连成功不会自动补发未确认操作"):
            self.assertIn(text, self.html)
        self.assertNotIn("自动重连开关", self.html)

    def test_recipe_copy_does_not_conflate_formats(self):
        curves = self.section("curves")
        for text in ("100 条工厂曲线", "本机压力／流量配方可调首段模式、各段目标、温度与液重",
                     "后续段遵循全局模式", "支持文本、JSON 与二维码卡片流转",
                     "外部导入先完整预览参数再保存", "旧版曲线库导入仍为只读参考"):
            self.assertIn(text, curves)
        self.assertIn("./import-official-curves.html", curves)
        self.assertIn("查看迁移指南", curves)

    def test_ai_and_machine_features_keep_boundaries(self):
        ai = self.section("ai")
        for text in ("DeepSeek Key", "读状态、曲线与历史采样", "回原生界面确认",
                     "也不会自动控机", "绝不改工厂曲线",
                     "单次最多联网搜索 4 次", "由你自己的 API 账户计费",
                     "本机统计非账单", "不进云备份",
                     "后台自动评价默认关闭", "非真实 API 输出"):
            self.assertIn(text, ai)
        faq = self.section("faq")
        for text in ("每日睡眠计划（可逐日微调）", "未知显示 —",
                     "应用内检查更新", "不等于硬件验收"):
            self.assertIn(text, faq)

    def test_comparison_demo_is_two_cups_and_labeled_example(self):
        compare = self.section("compare")
        for text in ("选 A、B 两杯", "压力、注水、秤重、温度",
                     "交互功能示意（示例数据，非 App 截图）",
                     "A · 实线", "B · 虚线", "同豆", "同曲线", "示例笔记",
                     "结束秤读数不等同最终出杯量",
                     "只客观呈现实测过程，不替你打分"):
            self.assertIn(text, compare)
        metrics = [a.get("data-metric") for tag, a in self.page.tags
                   if tag == "button" and "data-metric" in a]
        self.assertEqual(sorted(metrics), ["pressure", "temperature", "water", "weight"])
        self.assertEqual(compare.count('data-metric-group="'), 8)
        metric_buttons = [a for tag, a in self.page.tags
                          if tag == "button" and "data-metric" in a]
        self.assertTrue(all("hidden" in a for a in metric_buttons))
        self.assertIn("button.hidden = false", self.js)
        self.assertIn("demo-chart-desktop", compare)
        self.assertIn("demo-chart-mobile", compare)
        self.assertIn("脚本未启用时，图表固定显示压力示意曲线", compare)
        self.assertNotIn("第三杯", compare)
        self.assertNotIn("稳定性评分排名", compare)

    def test_scale_copy_names_models_and_verification(self):
        compatibility = self.section("compatibility")
        for text in ("BOOKOO", "Felicita", "TIMEMORE", "Acaia", "DiFluid",
                     "指定的型号与协议", "非品牌全系列", "独立秤工具"):
            self.assertIn(text, compatibility)
        self.assertNotIn("待验证", compatibility)
        self.assertNotIn("待实机验证", compatibility)
        self.assertNotIn("全品牌兼容", self.html)
        self.assertNotIn("全系列均兼容", self.html)

    def test_compatibility_table_keeps_all_rows_and_statuses(self):
        compatibility = self.section("compatibility")
        self.assertIn("没有 iPhone 或 iPad 版", compatibility)
        for text in ("固件 1.1.3 – 1.1.6",
                     "支持 1.1.3 至 1.1.6 固件控制，其余固件版本默认以只读模式查看",
                     "请以所下载版本的实际表现为准"):
            self.assertIn(text, compatibility)
        self.assertEqual(compatibility.count('<th scope="row">'), 9)
        rows = {
            "BOOKOO，标准蓝牙协议": "重量、设备流速、电量、手动/自动去皮、按重停机",
            "Felicita，指定 ASCII 协议": "克单位重量、电量（社区经验估算）、手动/自动去皮、按重停机（协议支持；旧只读绑定支持 App 软件去皮、按重停机与电量估算，重新扫描选择可切回硬件去皮）",
            "TIMEMORE DOT，TES017": "重量、设备流速、电量、手动/自动去皮、按重停机（协议支持）",
            "TIMEMORE Basic3 Link，TES016": "重量、设备流速、电量、手动/自动去皮、按重停机（协议支持）",
            "TIMEMORE Black Mirror ESP，TES015": "重量、设备流速、电量、手动/自动去皮、按重停机（协议支持）",
            "旧款 TIMEMORE，广播名 timemore scale": "指定协议的重量读数、App 软件去皮（秤屏显示毛重）、按重停机（无电量与单位字段，请确认秤端为克单位）",
            "Acaia A，PROCHBT / ACAIA": "克单位重量、电量、手动/自动去皮、按重停机（协议支持）",
            "Acaia AP，LUNAR / PEARL / PYXIS": "克单位重量、电量、手动/自动去皮、按重停机（协议支持）",
            "DiFluid，Microbalance / difluid / Mb Ti": "克单位重量、电量、手动/自动去皮、按重停机（协议支持；最低固件 V300 / V010）",
        }
        for model, capability in rows.items():
            self.assertIn(model, compatibility)
            self.assertIn(capability, compatibility)
        for text in ("不代表品牌全系列兼容",
                     "仅广播为 ULTRA（不含 BOOKOO）的旧别名按协议支持去皮与按重停机，只读协议秤通过 App 软件去皮实现归零与按重停机（秤屏仍显示毛重）"):
            self.assertIn(text, compatibility)

    def test_data_and_version_boundaries(self):
        download = self.section("download")
        for text in ("请勿无人看守", "近期记录保留 30 天／最多 500 条",
                     "长期复盘单存", "ZIP 仅导出不回导", "旧数据不自动迁移",
                     "未知固件锁定只读", "切勿卸载旧版或清数据",
                     "不要依赖按目标重量自动停水"):
            self.assertIn(text, download)
        faq = self.section("faq")
        for text in ("可导出 ZIP", "可导出 JSON",
                     "不会读取旧版私有目录"):
            self.assertIn(text, faq)
        for forbidden in ("一键备份恢复", "云同步", "在线配方社区",
                          "自动扣豆", "iOS 版", "秒连", "永不掉线",
                          "官方 App 没有", "比官方", "最佳萃取", "自动找出最佳"):
            self.assertTrue(forbidden not in self.html, forbidden)

    def test_download_has_verified_progressive_link_and_static_release_fallback(self):
        self.assertEqual([link for link in self.page.links if link.endswith(".apk")], [])
        self.assertEqual(self.page.links.count(RELEASES), 1)
        self.assertNotIn("/releases/latest", self.html)
        self.assertNotIn("download=", self.html)
        direct, = [a for tag, a in self.page.tags if tag == "a" and "data-direct-apk" in a]
        fallback, = [a for tag, a in self.page.tags if tag == "a" and "data-download-release" in a]
        self.assertIn("hidden", direct)
        self.assertEqual(direct["href"], "#download")
        self.assertNotIn("hidden", fallback)
        self.assertEqual(fallback["href"], RELEASES)
        self.assertIn("index.downloadUrl !== apkUrl", self.js)
        self.assertIn("index.releaseUrl !== releaseUrl", self.js)
        self.assertIn("directApk.href = cnbApkUrl", self.js)
        self.assertIn("directApk.hidden = false", self.js)
        download = self.section("download")
        before_button = download.split(f'href="{RELEASES}"', 1)[0]
        self.assertNotIn("<details", before_button)
        self.assertIn("Alpha 测试版", before_button)
        self.assertGreater(download.index('class="risk"'), download.index(f'href="{RELEASES}"'))
        for text in ("请勿无人看守", "不要依赖按目标重量自动停水", "状态异常时先看机器",
                     "不要连续发指令", "切勿卸载旧版或清数据",
                     "旧数据不自动迁移", "io.openhoyi.mobile", "SHA-256",
                     "核对版本与哈希", "机器与秤分开连", "初次冲煮留在机旁",
                     "保留机身停水方式", "加入微信交流群"):
            self.assertIn(text, download)
        self.assertIn('href="#support"', download)

    def test_support_channels_are_linked(self):
        expected = {
            "assets/sponsor/wechat-pay.png": (1180, 1607),
            "assets/community/wechat-group.png": (1090, 1523),
        }
        for relative, size in expected.items():
            with self.subTest(asset=relative):
                data = (SITE / relative).read_bytes()
                self.assertEqual(data[:8], b"\x89PNG\r\n\x1a\n")
                self.assertEqual(struct.unpack(">II", data[16:24]), size)
                self.assertTrue(any(urlsplit(asset).path == f'./{relative}' for asset in self.page.assets))
                self.assertIn(f'width="{size[0]}" height="{size[1]}"', self.html)
        group = SITE / "assets/community/wechat-group.png"
        self.assertEqual(hashlib.sha256(group.read_bytes()).hexdigest(),
                         "313f90328d62b94efe8e9e8fb2b26eaafb3898466bf58ec236455c45afa7881c")
        self.assertIn('wechat-group.png?v=20270101', self.html)
        self.assertIn("1 月 8 日前有效", self.html)
        support = self.section("support")
        for text in ("请我喝杯咖啡", "OpenHOYI 交流群", "自愿赞助", "群二维码会过期",
                     "应用版本、设备型号与脱敏日志"):
            self.assertIn(text, support)
        self.assertIn(ISSUES, self.page.links)
        self.assertIn(REPO, self.page.links)
        readme = (ROOT / "README.md").read_text()
        self.assertIn("## 赞助与交流", readme)
        for relative in expected:
            self.assertIn(f"site/{relative}", readme)

    def test_local_progressive_enhancement(self):
        scripts = [a for tag, a in self.page.tags if tag == "script"]
        self.assertEqual(len(scripts), 1)
        self.assertEqual(scripts[0]["src"], "./product.js")
        self.assertIn("defer", scripts[0])
        for tag, attrs in self.page.tags:
            self.assertNotIn(tag, ("iframe", "form"))
            self.assertFalse(any(key.startswith("on") for key in attrs))
        self.assertLess(len(self.js.encode()), 9000)
        # One same-origin update read is allowed. No extra network requests or
        # arbitrary outbound links may be added to the progressive enhancement.
        request = "fetch('./updates/dev.json', { signal: controller.signal, cache: 'no-cache', redirect: 'error' })"
        github = "https://github.com/${repository}/releases"
        cnb = "https://cnb.cool/openhoyi/openhoyi/-/releases/download/${tag}/${filename}"
        self.assertEqual(self.js.count(request), 1)
        self.assertEqual(self.js.count(github), 1)
        self.assertEqual(self.js.count(cnb), 1)
        local_js = self.js.replace(request, "", 1).replace(github, "", 1).replace(cnb, "", 1)
        for forbidden in ("fetch(", "XMLHttpRequest", "WebSocket", "navigator.bluetooth",
                          "sendBeacon", "eval(", "https://", "clipboard"):
            self.assertNotIn(forbidden, local_js)
        self.assertIn("showModal", self.js)
        self.assertIn("preventScroll: true", self.js)
        self.assertTrue(any(tag == "dialog" and a.get("aria-labelledby") == "viewer-title"
                            for tag, a in self.page.tags))
        for detail in ("alpha", "image-source", "package", "risk"):
            self.assertTrue(self.page.has("details", "id", detail)
                            or self.page.has("aside", "id", detail), detail)
        for forbidden in ("@import", "@font-face", "url("):
            self.assertNotIn(forbidden, self.css)

    def test_screens_are_real_interface_and_fully_traceable(self):
        screens = {s["name"]: s for s in self.provenance["screens"]}
        self.assertEqual(set(screens), set(SCREENS))
        # Seven entry points open the six provenance originals; five more open Today's Bean Menu captures.
        all_shots = [(urlsplit(a.get("href", "")).path,
                      int(a.get("data-focus-x", 0)), int(a.get("data-focus-y", 0)))
                     for tag, a in self.page.tags if tag == "a" and "data-view-image" in a]
        shots = [(path.rsplit("/", 1)[-1], x, y) for path, x, y in all_shots if "/assets/screens/" in path]
        menu_shots = [(path.rsplit("/", 1)[-1], x, y) for path, x, y in all_shots if "/assets/bean-menu/" in path]
        self.assertEqual(len(shots) + len(menu_shots), len(all_shots))
        self.assertEqual(len(shots), 7)
        self.assertEqual(len(menu_shots), len(BEAN_MENU_ASSETS))
        for name, x, y in shots:
            with self.subTest(image=name):
                key = name.replace(".png", "")
                screen = screens[key]
                rev = SCREEN_REVISIONS[key]
                self.assertIn(f"./assets/screens/originals/{name}?v={rev}", self.page.links)
                self.assertTrue(0 <= x <= screen["width"] and 0 <= y <= screen["height"])
        for name, x, y in menu_shots:
            with self.subTest(bean_menu_image=name):
                w, h = BEAN_MENU_ASSETS[name]
                self.assertIn(f"./assets/bean-menu/{name}?v={BEAN_MENU_REVISION}", self.page.links)
                self.assertTrue(0 <= x <= w and 0 <= y <= h)
        for name in SCREENS:
            with self.subTest(display=name):
                rev = SCREEN_REVISIONS[name]
                self.assertIn(f'./assets/screens/{name}.png?v={rev}', self.html)
        self.assertNotIn("<picture>", self.html)
        self.assertNotIn("-detail.png", self.html)
        self.assertIn("系统栏已裁掉", self.html)
        self.assertIn("不是 CI 流水线或可重现构建", self.html)

    def test_local_tablet_screenshot_provenance(self):
        self.assertEqual(self.provenance["schema"], 5)
        self.assertEqual(self.provenance["kind"], "local-tablet-mock-screenshots")
        self.assertEqual(self.provenance["sourceSha"], APP_SOURCE_SHA)
        self.assertIs(self.provenance["sourceCommitVerified"], False)
        verification = self.provenance["sourceVerification"]
        self.assertIn("Local tablet binary inspection", verification["method"])
        self.assertIn("not a reproducible build", verification["scope"])
        self.assertEqual(verification["referenceDevelopCommit"], APP_SOURCE_SHA)
        self.assertEqual(self.provenance["captureMethod"], "adb exec-out screencap -p")
        device = self.provenance["device"]
        self.assertEqual(device["model"], "M2105K81AC")
        self.assertEqual(device["androidRelease"], "13")
        self.assertEqual(device["display"], "2560x1600 landscape")
        self.assertEqual(device["densityDpi"], 360)
        app = self.provenance["appBuild"]
        self.assertEqual(app["package"], "io.openhoyi.mobile.mock")
        self.assertEqual(app["versionName"], "0.2.0-local.170")
        self.assertEqual(app["versionCode"], 170)
        self.assertEqual(app["apkSha256"], "5de8350790e140cb182701835ff2605d1bb9900420a11f0fdcfa6434e18e9505")
        self.assertEqual(app["signerSha256"], "c0f426397c43ff9a8a4ecd3d1159b124584161b6163c375338e84ca6966a0f54")
        self.assertIs(app["binaryIdentityVerified"], True)
        for text in ("本机 Xiaomi Pad 5（Android 13）", "Studio 浅色风格",
                     "versionCode 170", "对照开发基线 e5fa0090",
                     "APK SHA-256 5de83507", "本地模拟采集",
                     "不是 CI 流水线或可重现构建", "不是真机萃取或硬件验收", "模拟数据"):
            self.assertIn(text, self.html)
        self.assertNotIn("7a22e6cb", self.html)
        self.assertNotIn("云端", self.html)
        self.assertNotIn("模拟器", self.html)
        self.assertIn("模拟演示版", self.html)
        for screen in self.provenance["screens"]:
            with self.subTest(screen=screen["name"]):
                self.assertIn(screen["theme"], ("light", "dark"))
                self.assertEqual(screen["style"], "studio")
                self.assertRegex(screen["sourceCapture"], r"^\d{2}-mock-.*\.png$")
                self.assertEqual(screen["captureDate"], SCREEN_CAPTURE_DATES[screen["name"]])
                self.assertEqual(screen["sourceProfile"], "M2105K81AC / Android 13 / 2560x1600 / Mock")
                self.assertIn("Contiguous crop", screen["displayTreatment"])
                crop = screen["displayCropPx"]
                self.assertEqual(crop, [0, 60, 2560, 1564])
                for file_key, hash_key, size in (
                    ("original", "sha256", (screen["width"], screen["height"])),
                    ("display", "displaySha256", (crop[2] - crop[0], crop[3] - crop[1])),
                ):
                    asset = (SITE / "assets/screens" / screen[file_key]).resolve()
                    self.assertTrue(asset.is_relative_to((SITE / "assets/screens").resolve()))
                    data = asset.read_bytes()
                    self.assertEqual(data[:8], b"\x89PNG\r\n\x1a\n")
                    self.assertEqual(struct.unpack(">II", data[16:24]), size)
                    self.assertEqual(hashlib.sha256(data).hexdigest(), screen[hash_key])

    def test_every_page_image_matches_its_png_bytes(self):
        for tag, attrs in self.page.tags:
            if tag != "img":
                continue
            path = urlsplit(attrs["src"]).path
            asset = (SITE / unquote(path)).resolve()
            self.assertTrue(asset.is_file(), path)
            width, height = int(attrs["width"]), int(attrs["height"])
            source_width, source_height = self.png_size(asset)
            if path.startswith(("./assets/screens/", "./assets/bean-menu/", "./assets/sponsor/", "./assets/community/")):
                self.assertEqual((width, height), (source_width, source_height), path)
            else:
                # Brand icons are rendered below intrinsic size; keep the aspect ratio exact.
                self.assertAlmostEqual(width / height, source_width / source_height, places=2, msg=path)

    def test_no_unused_page_assets(self):
        screens = SITE / "assets/screens"
        referenced = {urlsplit(href).path.lstrip("./") for href in
                      self.page.links + self.page.assets if "/screens/" in href}
        on_disk = {str(path.relative_to(SITE)) for path in screens.rglob("*.png")}
        self.assertEqual(sorted(on_disk - referenced), [])
        for name in referenced:
            self.assertTrue((SITE / name).is_file(), name)
        brand = SITE / "assets/brand"
        for path in brand.iterdir():
            if path.name == "manifest.json":
                continue
            self.assertIn(f"./assets/brand/{path.name}", self.html)

    def test_brand_icons_follow_the_committed_design(self):
        brand = SITE / "assets/brand"
        manifest = json.loads((brand / "manifest.json").read_text())
        self.assertEqual(manifest["kind"], "site-app-icons")
        for source in manifest["sources"]:
            path = ROOT / source["file"]
            self.assertEqual(hashlib.sha256(path.read_bytes()).hexdigest(), source["sha256"])
        for output in manifest["outputs"]:
            path = brand / output["file"]
            data = path.read_bytes()
            self.assertEqual(data[:8], b"\x89PNG\r\n\x1a\n")
            self.assertEqual(struct.unpack(">II", data[16:24]),
                             (output["width"], output["height"]))
            self.assertEqual(hashlib.sha256(data).hexdigest(), output["sha256"])
        for href in ("./assets/brand/favicon-32.png", "./assets/brand/apple-touch-icon-180.png"):
            self.assertIn(f'href="{href}"', self.html)
        self.assertIn('src="./assets/brand/icon-release-256.png"', self.html)
        # The Mock build is a developer tool; the user-facing page must not surface it.
        self.assertNotIn("Mock", self.html)
        self.assertNotIn("mock", self.html)

    def test_official_curve_guide(self):
        guide = (SITE / "import-official-curves.html").read_text()
        page = Page(guide)
        js = (SITE / "import-guide.js").read_text()
        self.assertIn("./import-official-curves.html", self.html)
        self.assertEqual(len(page.ids), len(set(page.ids)))
        self.assertEqual(sum(tag == "h1" for tag, _ in page.tags), 1)
        for href in page.links + page.assets:
            # Hidden download link is populated only from a verified index.
            if not href:
                continue
            url = urlsplit(href)
            if url.scheme:
                self.assertEqual(url.scheme, "https")
                self.assertEqual(url.netloc, "github.com")
            elif url.path:
                path = (SITE / unquote(url.path)).resolve()
                self.assertTrue(path.is_relative_to(SITE.resolve()))
                self.assertTrue(path.is_file(), href)
            elif url.fragment:
                self.assertIn(url.fragment, page.ids)
        for text in ("同版本", "多张截图", "不让 AI 猜", "核对", "旧版本", "纯 JSON"):
            self.assertIn(text, guide)
        self.assertNotIn("releases/latest", guide + js)
        self.assertIn("index.available !== true", js)
        self.assertIn("index.downloadUrl !== expected", js)
        self.assertIn("requested !== index.releaseTag", js)
        self.assertIn("AbortController", js)
        self.assertNotIn("innerHTML", js)

    def test_curve_share_landing_page(self):
        curve_dir = SITE / "curve"
        html = (curve_dir / "index.html").read_text()
        css = (curve_dir / "curve.css").read_text()
        js = (curve_dir / "curve.js").read_text()
        page = Page(html)
        self.assertEqual(len(page.ids), len(set(page.ids)))
        for tag, attrs in page.tags:
            self.assertNotIn(tag, ("iframe", "form"))
            self.assertFalse(any(key.startswith("on") for key in attrs))
            if tag == "button":
                self.assertEqual(attrs.get("type"), "button")
        for href in page.links + page.assets:
            if not href or href == "#":
                continue
            url = urlsplit(href)
            if url.scheme:
                self.assertEqual(url.scheme, "https")
                self.assertEqual(url.netloc, "github.com")
            elif url.path:
                target = (curve_dir / unquote(url.path)).resolve()
                self.assertTrue(target.is_relative_to(SITE.resolve()), href)
                self.assertTrue(target.exists(), href)
        for forbidden in ("@import", "@font-face", "url("):
            self.assertNotIn(forbidden, css)
        self.assertIn("[hidden] { display: none !important; }", css)
        self.assertNotIn("innerHTML", js)
        self.assertNotIn("releases/latest", html + js)
        self.assertIn('href="../#download"', html)
        self.assertIn('src="../assets/brand/icon-release-256.png"', html)
        self.assertIn("openhoyi://curve#", js)
        self.assertIn("MicroMessenger", js)
        self.assertIn("UNSUPPORTED_VERSION", js)
        self.assertIn("配方数据仅存本地链接片段（#），不会上传到任何服务器", html)
        # Cross-platform binary golden vector (v1) + v2 sequence codecs + future v3 check against Kotlin CurveShareCodecTest.
        import shutil, subprocess
        node = shutil.which("node")
        if node:
            vector = "AXddDtgAZAIECP-DHgCWIAD6GAD6EADIABzmtYXng5joirHpppkgwrcg5Y-Y5rWB5riQ6ZmNnIA"
            probe = (
                "const c = require(process.argv[1]);"
                "const b64u = (u8) => Buffer.from(u8).toString('base64').replace(/\\+/g,'-').replace(/\\//g,'_').replace(/=+$/,'');"
                "const fromB64u = (s) => { let p = s.replace(/-/g,'+').replace(/_/g,'/'); while (p.length % 4) p += '='; return new Uint8Array(Buffer.from(p, 'base64')); };"
                "const frame = (body) => {"
                "  const out = new Uint8Array(body.length + 2);"
                "  out.set(body, 0);"
                "  const crc = c.crc16(out, body.length);"
                "  out[body.length] = (crc >> 8) & 0xff; out[body.length + 1] = crc & 0xff;"
                "  return out;"
                "};"
                "const d = c.decodePayload(process.argv[2]);"
                "if (d.kind !== 'curve' || d.version !== 1) process.exit(1);"
                "let bad = false;"
                "try { c.decodePayload(process.argv[2].slice(0, -1) + 'B'); } catch (_) { bad = true; }"
                "if (!bad) process.exit(2);"
                # 1. v2 auto-pour payload matching CurveShareCodec.kt wire format
                "const apName = Buffer.from('浅烘五段变温', 'utf8');"
                "const apBody = new Uint8Array(["
                "  2, 0, 0x4e, 0x20, (apName.length >> 8) & 0xff, apName.length & 0xff, ...apName,"
                "  0x07, 5, 45, 50, 40, 30, 35, 96, 90, 3, 0x00, 0x96"
                "]);"
                "const apDecoded = c.decodePayload(b64u(frame(apBody)));"
                "const apSummary = c.summarizeSequence(apDecoded);"
                # 2. v2 custom-group payload embedding the Kotlin golden v1 body + a low-pressure v1 body
                "const goldenBytes = fromB64u(process.argv[2]);"
                "const goldenBody = goldenBytes.slice(0, goldenBytes.length - 2);"
                "const step1Name = Buffer.from('润湿', 'utf8');"
                "const step1CurveName = Buffer.from('Gentle', 'utf8');"
                "const step1Body = new Uint8Array(["
                "  1, 0x11, 92, 0x00, 0x00,"
                "  15, 0x01, 0x90, 20, 0x01, 0x90,"
                "  (step1CurveName.length >> 8) & 0xff, step1CurveName.length & 0xff, ...step1CurveName"
                "]);"
                "const step2Name = Buffer.from('主萃', 'utf8');"
                "const grpName = Buffer.from('混合多曲线编排', 'utf8');"
                "const grpBody = new Uint8Array(["
                "  2, 1, 0x00, 0x00, (grpName.length >> 8) & 0xff, grpName.length & 0xff, ...grpName,"
                "  2, 2,"
                "  1, 15, (step1Name.length >> 8) & 0xff, step1Name.length & 0xff, ...step1Name,"
                "  (step1Body.length >> 8) & 0xff, step1Body.length & 0xff, ...step1Body,"
                "  2, 10, (step2Name.length >> 8) & 0xff, step2Name.length & 0xff, ...step2Name,"
                "  (goldenBody.length >> 8) & 0xff, goldenBody.length & 0xff, ...goldenBody"
                "]);"
                "const grpDecoded = c.decodePayload(b64u(frame(grpBody)));"
                "const grpSummary = c.summarizeSequence(grpDecoded);"
                # 3. v3 weight-first advanced curve payload matching CurveShareCodec.kt v3 wire format
                "const advName = Buffer.from('五段液重优先', 'utf8');"
                "const st0Name = Buffer.from('润粉', 'utf8');"
                "const st1Name = Buffer.from('闷蒸', 'utf8');"
                "const st2Name = Buffer.from('主萃', 'utf8');"
                "const advBody = new Uint8Array(["
                "  3, 0x02, 94, 0x0f, 0xa0, 0x00, 0x78, 2, 3,"
                "  (2 | (2 << 3) | 0x40 | 0x80), 30, 0x00, 0xc8, 20, 0x00, 0x1e, st0Name.length, ...st0Name,"
                "  (3 | (1 << 3)), 0, 0x00, 0x12, st1Name.length, ...st1Name,"
                "  (1 | (0 << 3)), 85, 0x0f, 0xa0, st2Name.length, ...st2Name,"
                "  (advName.length >> 8) & 0xff, advName.length & 0xff, ...advName"
                "]);"
                "const advDecoded = c.decodePayload(b64u(frame(advBody)));"
                # 4. v4 advanced curve payload (pressure/flow triggers + dual OR conditions)
                "const v4Name = Buffer.from('Decent 压流混搭', 'utf8');"
                "const v4s0 = Buffer.from('建压', 'utf8');"
                "const v4s1 = Buffer.from('收尾', 'utf8');"
                "const v4Body = new Uint8Array(["
                "  4, 0x02, 92, 0x0e, 0x10, 0x00, 0x00, 1, 2,"
                "  (2 | (3 << 3) | 0x40), (0x01 | (2 << 1)), 40, 0x00, 0x28, 0x01, 0x2c, 20, v4s0.length, ...v4s0,"
                "  (0 | (0 << 3)), (0x01 | (4 << 1)), 85, 0x0e, 0x10, 0x00, 0x14, v4s1.length, ...v4s1,"
                "  (v4Name.length >> 8) & 0xff, v4Name.length & 0xff, ...v4Name"
                "]);"
                "const v4Decoded = c.decodePayload(b64u(frame(v4Body)));"
                # 5. Future v5 with valid CRC -> UNSUPPORTED_VERSION (foundVersion=5, maxSupportedVersion=4)
                "const v5 = frame(new Uint8Array([5, 1, 2, 3]));"
                "let vErr = null;"
                "try { c.decodePayload(b64u(v5)); } catch (e) { vErr = e; }"
                "if (!vErr || vErr.code !== 'UNSUPPORTED_VERSION' || vErr.foundVersion !== 5 || vErr.maxSupportedVersion !== 4) process.exit(3);"
                # 6. Corrupted-CRC v5 must NOT throw UNSUPPORTED_VERSION
                "v5[v5.length - 1] ^= 0xff;"
                "let badErr = null;"
                "try { c.decodePayload(b64u(v5)); } catch (e) { badErr = e; }"
                "if (!badErr || badErr.code === 'UNSUPPORTED_VERSION') process.exit(4);"
                # 7. Version 0 with valid CRC must NOT throw UNSUPPORTED_VERSION
                "const v0 = frame(new Uint8Array([0, 1, 2, 3]));"
                "let v0Err = null;"
                "try { c.decodePayload(b64u(v0)); } catch (e) { v0Err = e; }"
                "if (!v0Err || v0Err.code === 'UNSUPPORTED_VERSION') process.exit(5);"
                "console.log(JSON.stringify({ v1: d, autoPour: apDecoded, autoPourSummary: apSummary, customGroup: grpDecoded, customGroupSummary: grpSummary, v3: advDecoded, v4: v4Decoded }));"
            )
            out = subprocess.check_output([node, "-e", probe, str(curve_dir / "curve.js"), vector], text=True)
            result = json.loads(out)
            parsed = result["v1"]
            self.assertEqual(parsed["kind"], "curve")
            self.assertEqual(parsed["version"], 1)
            self.assertEqual(parsed["name"], "浅烘花香 · 变流渐降")
            self.assertEqual(parsed["temperatureC"], 93)
            self.assertEqual(parsed["targetHundredthsGram"], 3800)
            self.assertEqual(parsed["totalWaterLimitMl"], 100)
            self.assertEqual(parsed["controlMode"], "flow")
            self.assertEqual(len(parsed["stages"]), 4)
            self.assertEqual(parsed["configuration"]["compensationHundredthsGram"], -125)

            ap = result["autoPour"]
            ap_sum = result["autoPourSummary"]
            self.assertEqual(ap["kind"], "sequence")
            self.assertEqual(ap["version"], 2)
            self.assertEqual(ap["mode"], "auto-pour")
            self.assertEqual(ap["name"], "浅烘五段变温")
            self.assertEqual(ap["targetHundredthsGram"], 20000)
            self.assertEqual(ap["autoPour"]["pours"], 5)
            self.assertEqual(ap["autoPour"]["firstPourMl"], 50)
            self.assertEqual(ap["autoPour"]["firstCycleSeconds"], 35)
            self.assertEqual(ap["autoPour"]["startTemperatureC"], 96)
            self.assertEqual(ap["autoPour"]["laterTemperatureC"], 90)
            self.assertEqual(ap["autoPour"]["changeAtPour"], 3)
            self.assertEqual(ap["autoPour"]["doseTenthsGram"], 150)
            self.assertEqual(ap_sum["totalPlannedWaterMl"], 230)
            self.assertEqual(ap_sum["estimatedTotalSeconds"], 136)
            self.assertEqual(len(ap_sum["segments"]), 9)
            self.assertFalse(ap_sum["hasHighPressureChannelingRisk"])

            grp = result["customGroup"]
            grp_sum = result["customGroupSummary"]
            self.assertEqual(grp["kind"], "sequence")
            self.assertEqual(grp["version"], 2)
            self.assertEqual(grp["mode"], "custom-group")
            self.assertEqual(grp["name"], "混合多曲线编排")
            self.assertEqual(grp["customGroup"]["groupRepeatCount"], 2)

            v3 = result["v3"]
            self.assertEqual(v3["kind"], "advanced_curve")
            self.assertEqual(v3["version"], 3)
            self.assertEqual(v3["schema"], 4)
            self.assertEqual(v3["name"], "五段液重优先")
            self.assertEqual(v3["category"], "浅烘")
            self.assertEqual(v3["temperatureC"], 94)
            self.assertEqual(v3["compensationHundredthsGram"], 120)
            self.assertTrue(v3["requiresScale"])
            self.assertEqual(v3["finalTargetWeightHundredthsGram"], 4000)
            self.assertEqual(len(v3["stages"]), 3)
            self.assertEqual(v3["stages"][0]["action"], "flow")
            self.assertEqual(v3["stages"][0]["safetyTimeoutSeconds"], 20)
            self.assertEqual(v3["stages"][0]["safetyWaterMl"], 30)
            self.assertEqual(v3["stages"][1]["action"], "bloom")
            self.assertEqual(v3["stages"][1]["exitValue"], 18)
            self.assertEqual(v3["stages"][2]["action"], "pressure_follow")

            v4 = result["v4"]
            self.assertEqual(v4["kind"], "advanced_curve")
            self.assertEqual(v4["version"], 4)
            self.assertEqual(v4["name"], "Decent 压流混搭")
            self.assertEqual(v4["category"], "中烘")
            self.assertEqual(v4["stages"][0]["exitType"], "pressure_over")
            self.assertEqual(v4["stages"][0]["exitValue"], 40)
            self.assertEqual(v4["stages"][0]["secondaryExitCondition"], {"type": "water", "value": 300})
            self.assertEqual(v4["stages"][1]["exitType"], "weight")
            self.assertEqual(v4["stages"][1]["exitValue"], 3600)
            self.assertEqual(v4["stages"][1]["secondaryExitCondition"], {"type": "pressure_under", "value": 20})
            self.assertIn("点击下方直接拉起 OpenHOYI 导入预览", (curve_dir / "index.html").read_text(encoding="utf-8"))
            self.assertIn("点击下方直接拉起 OpenHOYI 导入预览", (curve_dir / "curve.js").read_text(encoding="utf-8"))
            self.assertIn(".stage-sub-token", (curve_dir / "curve.css").read_text(encoding="utf-8"))
            self.assertEqual(len(grp["customGroup"]["steps"]), 2)
            self.assertEqual(grp["customGroup"]["steps"][0]["stepName"], "润湿")
            self.assertEqual(grp["customGroup"]["steps"][1]["curve"]["name"], "浅烘花香 · 变流渐降")
            self.assertEqual(grp_sum["totalRunsCount"], 6)
            self.assertEqual(grp_sum["totalPlannedWaterMl"], 560)
            self.assertEqual(grp_sum["maxPressureTenthsBar"], 30)
            self.assertTrue(grp_sum["hasHighPressureChannelingRisk"])

    def test_deployment_scope(self):
        workflow = (ROOT / ".github/workflows/product-pages.yml").read_text()
        self.assertIn("github.ref == 'refs/heads/develop'", workflow)
        self.assertIn("github.event_name != 'pull_request'", workflow)
        self.assertIn("path: site", workflow)
        self.assertNotIn("path: .\n", workflow)


if __name__ == "__main__":
    unittest.main()
