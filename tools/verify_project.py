#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
静态校验器（不需要 JDK / Android SDK / Gradle）。

为什么需要它：在拿不到编译器的环境里写 Android 代码，最容易出的错不是逻辑，
而是"引用了不存在的东西"——@string 拼错、binding.xxx 和布局 id 对不上、
清单里少声明一个权限/类型。这类错误编译器一秒就能报，盲写却完全看不见。

这个脚本用文本分析把这些检查尽量做全，让每次改动都能先自查一遍。

用法：
    python tools/verify_project.py [工程根目录]

退出码：0 = 全部通过（可能有警告），1 = 有错误。
"""

import os
import re
import sys
import xml.etree.ElementTree as ET
from collections import defaultdict

# Windows 控制台默认是 GBK，输出中文 + 符号会直接抛 UnicodeEncodeError
try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")
except (AttributeError, OSError):
    pass

ANDROID_NS = "http://schemas.android.com/apk/res/android"

# ---------------------------------------------------------------- 数据结构

errors = []
warnings = []
infos = []


def err(check, msg):
    errors.append((check, msg))


def warn(check, msg):
    warnings.append((check, msg))


def note(check, msg):
    infos.append((check, msg))


class Project:
    def __init__(self, root):
        self.root = os.path.abspath(root)
        self.app = os.path.join(self.root, "app")
        self.main = os.path.join(self.app, "src", "main")
        self.java_dir = os.path.join(self.main, "java")
        self.res_dir = os.path.join(self.main, "res")
        self.manifest = os.path.join(self.main, "AndroidManifest.xml")

        self.xml_files = []      # 所有 xml
        self.kt_files = []       # 所有 kt
        self.resources = {}      # (type, name) -> 定义处
        self.layout_ids = {}     # layout 名 -> set(ids)
        self.all_ids = set()     # 全工程所有 @+id

    # ------------------------------------------------------------ 扫描

    def scan(self):
        for base, _dirs, files in os.walk(self.root):
            if os.sep + "build" + os.sep in base + os.sep:
                continue
            for f in files:
                p = os.path.join(base, f)
                if f.endswith(".xml"):
                    self.xml_files.append(p)
                elif f.endswith(".kt"):
                    self.kt_files.append(p)

        self.xml_files.sort()
        self.kt_files.sort()

    # ------------------------------------------------------ 资源索引

    def index_resources(self):
        # 1) res/values/*.xml 里的 <string>/<color>/<style>/<string-array>/<dimen>/<bool>/<integer>
        values_dir = os.path.join(self.res_dir, "values")
        if os.path.isdir(values_dir):
            for f in sorted(os.listdir(values_dir)):
                if not f.endswith(".xml"):
                    continue
                path = os.path.join(values_dir, f)
                try:
                    tree = ET.parse(path)
                except ET.ParseError as e:
                    err("xml-parse", "res/values/%s 解析失败：%s" % (f, e))
                    continue
                for node in tree.getroot():
                    tag = node.tag
                    name = node.get("name")
                    if not name:
                        continue
                    self.resources[(tag, name)] = "res/values/" + f

        # 2) 文件型资源：按目录名判断类型
        if os.path.isdir(self.res_dir):
            for sub in sorted(os.listdir(self.res_dir)):
                sub_path = os.path.join(self.res_dir, sub)
                if not os.path.isdir(sub_path):
                    continue
                # 处理 drawable-xxhdpi / mipmap-anydpi-v26 这类限定符目录
                res_type = sub.split("-")[0]
                if res_type not in ("drawable", "mipmap", "layout", "menu", "anim", "color", "xml"):
                    continue
                for f in sorted(os.listdir(sub_path)):
                    name, ext = os.path.splitext(f)
                    if ext.lower() not in (".xml", ".png", ".jpg", ".jpeg", ".webp", ".9"):
                        continue
                    if name.endswith(".9"):
                        name = name[:-2]
                    self.resources.setdefault(
                        (res_type, name), "res/%s/%s" % (sub, f)
                    )

    # -------------------------------------------------- 布局 id 索引

    def index_layout_ids(self):
        layout_dir_root = os.path.join(self.res_dir)
        for base, _dirs, files in os.walk(layout_dir_root):
            res_type = os.path.basename(base).split("-")[0]
            if res_type not in ("layout", "menu"):
                continue
            layout_name = None
            for f in sorted(files):
                if not f.endswith(".xml"):
                    continue
                path = os.path.join(base, f)
                layout_name = os.path.splitext(f)[0]
                try:
                    tree = ET.parse(path)
                except ET.ParseError:
                    continue
                ids = set()
                for node in tree.iter():
                    for key, val in node.attrib.items():
                        if key == "android:id" or key.endswith("}id") or key == "id":
                            if val.startswith("@+id/") or val.startswith("@id/"):
                                ids.add(val.split("/", 1)[1])
                if res_type == "layout":
                    self.layout_ids.setdefault(layout_name, set()).update(ids)
                self.all_ids.update(ids)

    # ------------------------------------------------------ 资源引用提取

    REF_RE = re.compile(r"@(?!\+)(?:android:)?([a-zA-Z_]+)/([A-Za-z0-9_.]+)")

    def collect_xml_refs(self):
        """返回 [(来源文件, 类型, 名称)]"""
        out = []
        for path in self.xml_files:
            rel = os.path.relpath(path, self.root)
            try:
                with open(path, "r", encoding="utf-8") as fh:
                    text = fh.read()
            except OSError:
                continue
            for m in self.REF_RE.finditer(text):
                out.append((rel, m.group(1), m.group(2)))
        return out

    KT_REF_RE = re.compile(r"\bR\.([a-zA-Z_]+)\.([A-Za-z0-9_]+)")

    def collect_kt_refs(self):
        out = []
        for path in self.kt_files:
            rel = os.path.relpath(path, self.root)
            try:
                with open(path, "r", encoding="utf-8") as fh:
                    text = fh.read()
            except OSError:
                continue
            for m in self.KT_REF_RE.finditer(text):
                # 跳过显式限定名，例如 android.R.layout.simple_list_item_1
                if m.start() > 0 and text[m.start() - 1] == ".":
                    continue
                res_type, name = m.group(1), m.group(2)
                if res_type == "id":
                    continue
                out.append((rel, res_type, name))
        return out


# ---------------------------------------------------------------- 各项检查

VALID_RES_TYPES = {
    "string", "color", "drawable", "mipmap", "layout", "style", "menu",
    "dimen", "bool", "integer", "array", "string-array", "integer-array",
    "attr", "anim", "font", "xml", "plurals", "fraction", "interpolator",
}


def check_resource_refs(p: Project):
    """所有 @type/name 和 R.type.name 都必须有定义

    只校验「本工程自己定义」的资源。库和框架自带的资源无法从源码静态得知
    （Material 库的 Widget.Material3.* 有几百个，android.R.layout.* 在 SDK 里），
    硬报会全是误报。这里靠命名约定区分：

      本工程约定的前缀：Widget.MeetingNotes. / TextAppearance.MeetingNotes. / Theme.MeetingNotes.
      框架前缀（跳过）：android. / androidx. / com.google.android.material. / Widget.Material / TextAppearance.Material

    所以规则是：**自定义样式统一用 MeetingNotes 前缀**，否则这个检查覆盖不到它。
    """
    seen = set()
    skipped = 0
    refs = p.collect_xml_refs() + p.collect_kt_refs()
    for rel, res_type, name in refs:
        if res_type not in VALID_RES_TYPES:
            continue
        if is_framework_resource(res_type, name):
            skipped += 1
            continue
        if (rel, res_type, name) in seen:
            continue
        seen.add((rel, res_type, name))

        if (res_type, name) in p.resources:
            continue

        # string-array 在 Kotlin/XML 里也写作 @array/，做一次映射
        alias = {"array": "string-array"}.get(res_type)
        if alias and (alias, name) in p.resources:
            continue

        err(
            "资源引用",
            "%s 引用了不存在的资源 @%s/%s" % (rel, res_type, name),
        )

    note("资源引用", "校验 %d 项自有资源引用，跳过 %d 项库/框架资源"
         % (len(seen), skipped))


FRAMEWORK_PREFIXES = (
    "android.",
    "androidx.",
    "com.google.android.material.",
    "Widget.Material",
    "TextAppearance.Material",
    "Theme.Material",
    "Base.Widget.Material",
)


def is_framework_resource(res_type, name):
    if res_type in ("style", "attr", "anim", "interpolator"):
        return any(name.startswith(pfx) for pfx in FRAMEWORK_PREFIXES)
    # R.layout.xxx / R.string.xxx 来自 androidx 或 com.google.android.material
    if res_type in ("layout", "string", "color", "drawable", "dimen", "id", "bool", "integer"):
        return any(name.startswith(pfx) for pfx in FRAMEWORK_PREFIXES)
    return False


def check_binding_ids(p: Project):
    """MainActivity 里的 binding.xxx 必须在对应布局里有 android:id"""
    for path in p.kt_files:
        rel = os.path.relpath(path, p.root)
        with open(path, "r", encoding="utf-8") as fh:
            text = fh.read()

        m = re.search(r"Activity(\w+)Binding", text)
        if not m:
            m = re.search(r"Dialog(\w+)Binding", text)
        if not m:
            continue

        # ActivityMainBinding -> activity_main
        raw = m.group(0)
        stem = raw[:-len("Binding")]
        snake = re.sub(r"(?<!^)(?=[A-Z])", "_", stem).lower()

        layout_file = os.path.join(p.res_dir, "layout", snake + ".xml")
        if not os.path.isfile(layout_file):
            err("ViewBinding", "%s 用了 %s，但找不到布局 res/layout/%s.xml"
                % (rel, raw, snake))
            continue

        ids = p.layout_ids.get(snake, set())
        used = set(re.findall(r"\bbinding\.([A-Za-z0-9_]+)", text))
        # viewBinding 会把 id 转成驼峰：container_transcript -> containerTranscript
        id_camel = {re.sub(r"_([a-z])", lambda mm: mm.group(1).upper(), i) for i in ids}

        for u in sorted(used):
            if u in id_camel or u == "root":
                continue
            err(
                "ViewBinding",
                "%s 用了 binding.%s，但 res/layout/%s.xml 里没有对应 id"
                % (rel, u, snake),
            )

        unused = sorted(id_camel - used)
        if unused:
            note("ViewBinding", "%s：布局里有 %d 个 id 未被代码使用（正常，可忽略）"
                 % (snake, len(unused)))


def check_kotlin_balance(p: Project):
    """括号/花括号平衡 + 字符串字面量未闭合"""
    for path in p.kt_files:
        rel = os.path.relpath(path, p.root)
        with open(path, "r", encoding="utf-8") as fh:
            text = fh.read()

        stripped = strip_kt(text)
        for open_ch, close_ch, label in (("{", "}", "花括号"), ("(", ")", "圆括号"), ("[", "]", "方括号")):
            diff = stripped.count(open_ch) - stripped.count(close_ch)
            if diff != 0:
                err("语法平衡", "%s 的%s不平衡（差 %d 个）" % (rel, label, diff))

        if stripped.count('"""') % 2 != 0:
            err("语法平衡", "%s 的三引号字符串未闭合" % rel)


def strip_kt(text):
    """去掉注释和字符串内容，避免里面的括号影响平衡判断"""
    out = []
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        # 行注释
        if ch == "/" and i + 1 < n and text[i + 1] == "/":
            while i < n and text[i] != "\n":
                i += 1
            continue
        # 块注释
        if ch == "/" and i + 1 < n and text[i + 1] == "*":
            i += 2
            while i + 1 < n and not (text[i] == "*" and text[i + 1] == "/"):
                i += 1
            i += 2
            continue
        # 三引号字符串
        if text.startswith('"""', i):
            i += 3
            while i + 2 < len(text) and not text.startswith('"""', i):
                i += 1
            i += 3
            out.append('""')
            continue
        # 普通字符串：保留引号本身，否则 "xxx" 后面那个引号会被当成变量名的一部分
        if ch == '"':
            i += 1
            while i < n:
                if text[i] == "\\":
                    i += 2
                    continue
                if text[i] == '"':
                    i += 1
                    break
                i += 1
            out.append('""')
            continue
        # 字符字面量
        if ch == "'":
            i += 1
            while i < n:
                if text[i] == "\\":
                    i += 2
                    continue
                if text[i] == "'":
                    i += 1
                    break
                i += 1
            out.append("''")
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def check_manifest(p: Project):
    if not os.path.isfile(p.manifest):
        err("清单", "找不到 AndroidManifest.xml")
        return

    try:
        tree = ET.parse(p.manifest)
    except ET.ParseError as e:
        err("清单", "AndroidManifest.xml 解析失败：%s" % e)
        return

    root = tree.getroot()
    declared_perms = set()
    for node in root.findall("uses-permission"):
        name = node.get("{%s}name" % ANDROID_NS)
        if name:
            declared_perms.add(name.split(".")[-1])

    # ---- 组件类是否真实存在
    known_classes = collect_kt_class_names(p)
    app_node = root.find("application")
    if app_node is None:
        err("清单", "<application> 缺失")
        return

    manifest_used_perms = set()

    for tag in ("activity", "service", "receiver", "provider"):
        for node in app_node.findall(tag):
            cls = node.get("{%s}name" % ANDROID_NS) or node.get("name")
            if cls and cls.startswith("."):
                simple = cls[1:].split(".")[-1]
                if simple not in known_classes:
                    err("清单", "<%s android:name=\"%s\"> 找不到对应的类定义" % (tag, cls))

            if tag != "service":
                continue

            # ---- 前台服务相关
            fgs_type = node.get("{%s}foregroundServiceType" % ANDROID_NS)
            is_fgs = fgs_type is not None
            if is_fgs:
                if "FOREGROUND_SERVICE" not in declared_perms:
                    err("清单", "服务声明了 foregroundServiceType 但没声明 FOREGROUND_SERVICE 权限")

                # Android 14 起，每种类型都要单独申请权限
                type_to_perm = {
                    "microphone": "FOREGROUND_SERVICE_MICROPHONE",
                    "camera": "FOREGROUND_SERVICE_CAMERA",
                    "location": "FOREGROUND_SERVICE_LOCATION",
                    "mediaProjection": "FOREGROUND_SERVICE_MEDIA_PROJECTION",
                    "phoneCall": "FOREGROUND_SERVICE_PHONE_CALL",
                    "connectedDevice": "FOREGROUND_SERVICE_CONNECTED_DEVICE",
                    "dataSync": "FOREGROUND_SERVICE_DATA_SYNC",
                    "mediaPlayback": "FOREGROUND_SERVICE_MEDIA_PLAYBACK",
                    "health": "FOREGROUND_SERVICE_HEALTH",
                }
                for t in [x.strip() for x in fgs_type.split("|")]:
                    needed = type_to_perm.get(t)
                    if needed and needed not in declared_perms:
                        err(
                            "清单",
                            "foregroundServiceType=\"%s\" 需要 <uses-permission android:name=\"android.permission.%s\"/>"
                            % (t, needed),
                        )

    # ---- 代码里用到的权限是否都声明了（只查我们自己包内的权限常量）
    code_perms = collect_kt_permission_refs(p)
    for perm, where in sorted(code_perms):
        if perm not in declared_perms:
            err("权限", "%s 请求了 %s，但清单里没有声明" % (where, perm))

    if "RECORD_AUDIO" not in declared_perms:
        err("权限", "缺少 RECORD_AUDIO：语音识别和录音都需要它")
    if "INTERNET" not in declared_perms:
        err("权限", "缺少 INTERNET：调用 DeepSeek 需要它")

    # ---- queries 声明（Android 11 包可见性）
    if root.find("queries") is None:
        warn("清单", "没有 <queries> 声明；Android 11+ 上 SpeechRecognizer 可能报不可用")

    # ---- 启动 Activity
    has_launcher = False
    for act in app_node.findall("activity"):
        for it in act.findall("intent-filter"):
            actions = [a.get("{%s}name" % ANDROID_NS) for a in it.findall("action")]
            if "android.intent.action.MAIN" in actions:
                has_launcher = True
                exported = act.get("{%s}exported" % ANDROID_NS)
                if exported != "true":
                    err("清单", "启动 Activity 必须 android:exported=\"true\"（Android 12+ 强制）")
    if not has_launcher:
        err("清单", "找不到带 MAIN action 的启动 Activity")

    # ---- stopWithTask（我们刻意依赖它）
    for svc in app_node.findall("service"):
        cls = svc.get("{%s}name" % ANDROID_NS) or ""
        if "RecorderService" in cls:
            swt = svc.get("{%s}stopWithTask" % ANDROID_NS)
            if swt != "false":
                warn(
                    "清单",
                    "RecorderService 建议 android:stopWithTask=\"false\"，"
                    "否则用户从最近任务划掉 App 会中断会议",
                )


def collect_kt_class_names(p: Project):
    names = set()
    for path in p.kt_files:
        with open(path, "r", encoding="utf-8") as fh:
            text = fh.read()
        pkg = ""
        m = re.search(r"^\s*package\s+([\w.]+)", text, re.M)
        if m:
            pkg = m.group(1)
        for m in re.finditer(r"^(?:@\w+\s+)*\s*(?:public\s+|internal\s+|private\s+)?"
                             r"(?:abstract\s+|open\s+|sealed\s+|data\s+|enum\s+)?"
                             r"(class|interface|object)\s+(\w+)", text, re.M):
            names.add(m.group(2))
        for m in re.finditer(r"^\s*fun\s+\w+\s*\(", text, re.M):
            pass
        if not pkg:
            warn("结构", "%s 缺少 package 声明" % os.path.relpath(path, p.root))
    return names


def collect_kt_permission_refs(p: Project):
    out = set()
    for path in p.kt_files:
        rel = os.path.relpath(path, p.root)
        with open(path, "r", encoding="utf-8") as fh:
            text = fh.read()
        for m in re.finditer(r"Manifest\.permission\.([A-Z_0-9]+)", text):
            out.add((m.group(1), rel))
    return out


def check_gradle(p: Project):
    app_gradle = os.path.join(p.app, "build.gradle.kts")
    root_gradle = os.path.join(p.root, "build.gradle.kts")

    for f in (app_gradle, root_gradle):
        if not os.path.isfile(f):
            err("构建", "缺少 %s" % os.path.relpath(f, p.root))

    if not os.path.isfile(app_gradle):
        return

    with open(app_gradle, "r", encoding="utf-8") as fh:
        g = fh.read()

    # material 版本必须够新，否则 Theme.Material3 / Widget.Material3.* 不存在
    m = re.search(r'material:material:(\d+)\.(\d+)\.(\d+)', g)
    if m:
        major, minor = int(m.group(1)), int(m.group(2))
        if (major, minor) < (1, 5):
            err("构建", "material 版本 %s.%s 过低，Theme.Material3 需要 1.5.0+" % (major, minor))
        else:
            note("构建", "material %s.%s.%s，支持 Material3 主题" % (major, minor, m.group(3)))
    else:
        warn("构建", "没找到 material 依赖")

    # KSP 版本必须与 Kotlin 版本严格配对
    km = re.search(r'kotlin\.android"\)\s+version\s+"([\d.]+)"', open(root_gradle, "r", encoding="utf-8").read()) \
        if os.path.isfile(root_gradle) else None
    kspm = re.search(r'ksp"\)\s+version\s+"([\d.]+)-([\d.]+)"', open(root_gradle, "r", encoding="utf-8").read()) \
        if os.path.isfile(root_gradle) else None
    if km and kspm:
        kotlin_ver = km.group(1)
        if kspm.group(1) != kotlin_ver:
            err(
                "构建",
                "KSP 版本前缀 %s 与 Kotlin 版本 %s 不一致，KSP 会拒绝加载插件"
                % (kspm.group(1), kotlin_ver),
            )
        else:
            note("构建", "Kotlin %s 与 KSP %s 版本匹配 ✓" % (kotlin_ver, kspm.group(1)))

    # Room 用了 @Database(exportSchema = true) 就必须给 schemaLocation
    uses_room = "androidx.room" in g
    if uses_room and "room.schemaLocation" not in g:
        warn("构建", "Room 的 exportSchema=true 但没配 room.schemaLocation，构建会告警")

    # viewBinding 是否开启（我们全程用 binding）
    if "viewBinding = true" not in g:
        err("构建", "没有开启 viewBinding = true，但代码里大量使用 ViewBinding")

    # minSdk 与 API 调用的一致性
    mm = re.search(r"minSdk\s*=\s*(\d+)", g)
    if mm:
        min_sdk = int(mm.group(1))
        note("构建", "minSdk = %d" % min_sdk)
        if min_sdk < 23:
            warn("构建", "minSdk < 23，代码里用到的 getColor(int)（API 23）会崩")


def check_room_entities(p: Project):
    """Room 实体自检：同一个实体内的列名不能重复。

    按 @Entity 块分开统计 —— startMs/endMs 在两个实体里都出现是正常的，
    真正的错误是**同一个实体**里两个属性映射到同一个列名。

    实现上按"属性 -> 列名"逐个解析，而不是分别扫注解和属性再拼起来，
    后者会因为跨行匹配写出重复计数（我第一版就踩了这个坑，报了 13 个假错误）。
    """
    for path in [f for f in p.kt_files if os.path.basename(f) == "Entities.kt"]:
        rel = os.path.relpath(path, p.root)
        with open(path, "r", encoding="utf-8") as fh:
            text = fh.read()

        blocks = re.split(r"\n(?=(?:@\w+[^\n]*\n)*data class\s+\w+Entity\b)", text)
        checked = 0

        for block in blocks:
            m = re.search(r"data class\s+(\w+Entity)\b", block)
            if not m:
                continue
            cls = m.group(1)
            checked += 1

            # 主构造里的参数：可选的注解们 + val/var + 属性名
            params = re.findall(
                r"((?:@\w+(?:\([^)]*\))?\s+)*)\b(?:val|var)\s+(\w+)\s*:",
                block,
                re.S,
            )

            prop_to_col = {}
            for annotations, prop in params:
                cm = re.search(r'@ColumnInfo\(\s*name\s*=\s*"(\w+)"', annotations)
                prop_to_col[prop] = cm.group(1) if cm else prop

            col_to_props = {}
            for prop, col in prop_to_col.items():
                col_to_props.setdefault(col, []).append(prop)

            for col, props in sorted(col_to_props.items()):
                if len(props) > 1:
                    err("Room", "%s 里有多个属性映射到同一列 `%s`：%s"
                        % (cls, col, ", ".join(props)))

        if checked:
            note("Room", "已检查 %s 中 %d 个实体的列名唯一性（%d 个属性）"
                 % (rel, checked, len(re.findall(r"\b(?:val|var)\s+\w+\s*:", text))))


def check_dao_queries(p: Project):
    """粗查 DAO 里 SQL 的表名/列名是否和实体对得上"""
    dao_files = [f for f in p.kt_files if os.path.basename(f) == "MeetingDao.kt"]
    entity_files = [f for f in p.kt_files if os.path.basename(f) == "Entities.kt"]
    if not dao_files or not entity_files:
        return

    with open(entity_files[0], "r", encoding="utf-8") as fh:
        ent = fh.read()

    tables = set(re.findall(r'@Entity\(\s*tableName\s*=\s*"(\w+)"', ent))
    # 实体属性名（用于校验 SQL 里的列；别名 columns 也算）
    cols = set(re.findall(r'@ColumnInfo\(name\s*=\s*"(\w+)"\)', ent))
    cols |= set(re.findall(r'^\s*val\s+(\w+)\s*:', ent, re.M))

    with open(dao_files[0], "r", encoding="utf-8") as fh:
        dao = fh.read()

    # 找所有的 SQL 字符串
    sqls = re.findall(r'"""(.*?)"""', dao, re.S)
    sqls += re.findall(r'"(SELECT [^"]+)"', dao)
    sqls += re.findall(r'"(UPDATE [^"]+)"', dao)
    sqls += re.findall(r'"(DELETE [^"]+)"', dao)

    for sql in sqls:
        flat = " ".join(sql.split())
        # FROM / JOIN / UPDATE / INTO 后面的表名
        for m in re.finditer(r"\b(?:FROM|JOIN|UPDATE|INTO)\s+(\w+)", flat, re.I):
            t = m.group(1)
            if t.lower() in ("select", "where", "set"):
                continue
            if t not in tables:
                err("Room SQL", "查询用到表 `%s`，但实体里只定义了 %s"
                    % (t, sorted(tables) or "无"))

    note("Room SQL", "共检查 %d 条查询，表名 %s" % (len(sqls), sorted(tables)))


# ---------------------------------------------------------------- 主流程

def check_kt_id_refs(p: Project):
    """代码里 R.id.xxx 必须真的有对应 @+id/xxx。

    之前故意跳过 id 类型 —— 因为 ViewBinding 的 binding.xxx 是驼峰属性、不是 R.id 常量。
    但**不带 binding 前缀**的 R.id.xxx（例如 onOptionsItemSelected 里的 R.id.action_export）
    写错是真会编译失败的，所以这里只查这种写法。
    """
    missing = 0
    checked = 0
    for path in p.kt_files:
        rel = os.path.relpath(path, p.root)
        with open(path, "r", encoding="utf-8") as fh:
            text = fh.read()
        for m in re.finditer(r"(?<![\w.])R\.id\.(\w+)", text):
            checked += 1
            name = m.group(1)
            if name not in p.all_ids:
                err("R.id", "%s 引用了 R.id.%s，但没有任何布局/菜单定义这个 id"
                    % (rel, name))
                missing += 1
    note("R.id", "校验 %d 处 R.id 引用，缺失 %d 个" % (checked, missing))


def collect_project_symbols(p: Project):
    """收集项目里定义的所有类/对象/接口名，以及顶层函数名"""
    names = set()
    for path in p.kt_files:
        with open(path, "r", encoding="utf-8") as fh:
            text = fh.read()
        for m in re.finditer(r"\b(?:class|interface|object)\s+(\w+)", text):
            names.add(m.group(1))
        for m in re.finditer(r"^\s*(?:suspend\s+)?fun\s+(?:<[^>]+>\s*)?(?:[\w.<>?]+\.)?(\w+)\s*\(",
                             text, re.M):
            names.add(m.group(1))
    return names


def check_project_imports(p: Project):
    """项目内部 import 指向的类必须真实存在。

    import 写错包名/类名（例如把 ui.SegmentAdapter 写成 UI.SegmentAdapter），
    是编译器必报的错，重构改名之后特别容易漏。
    """
    pkg_prefix = None
    for path in p.kt_files:
        with open(path, "r", encoding="utf-8") as fh:
            head = fh.read(4000)
        m = re.search(r"^\s*package\s+([\w.]+)", head, re.M)
        if m:
            parts = m.group(1).split(".")
            if len(parts) >= 2:
                pkg_prefix = ".".join(parts[:3])
            break

    if not pkg_prefix:
        warn("结构", "推断不出项目根包，跳过 import 检查")
        return

    defined = collect_project_symbols(p)
    checked = 0

    for path in p.kt_files:
        rel = os.path.relpath(path, p.root)
        with open(path, "r", encoding="utf-8") as fh:
            text = fh.read()
        for m in re.finditer(r"^\s*import\s+(" + re.escape(pkg_prefix) + r"[\w.]*)",
                             text, re.M):
            full = m.group(1)
            checked += 1
            if is_generated_symbol(full):
                continue
            if full in defined:
                continue
            last = full.rsplit(".", 1)[-1]
            if last in defined:
                continue
            err("import", "%s 导入了 %s，但项目里找不到这个类/对象" % (rel, full))

    note("import", "校验 %d 条项目内 import，已定义符号 %d 个" % (checked, len(defined)))


def is_generated_symbol(full):
    """编译期生成的符号，源码里当然找不到

    - R / R.xxx：AGP 生成的资源索引
    - *.databinding.*：ViewBinding 生成的绑定类
    """
    parts = full.split(".")
    if parts[-1] == "R":
        return True
    if "R" in parts and parts.index("R") == len(parts) - 2:
        return True
    return "databinding" in parts

def main():
    if len(sys.argv) > 1:
        root = sys.argv[1]
    else:
        root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

    if not os.path.isdir(root):
        print("工程目录不存在：%s" % root)
        return 2

    p = Project(root)
    p.scan()
    p.index_resources()
    p.index_layout_ids()

    check_gradle(p)
    check_manifest(p)
    check_resource_refs(p)
    check_binding_ids(p)
    check_kt_id_refs(p)
    check_project_imports(p)
    check_kotlin_balance(p)
    check_room_entities(p)
    check_dao_queries(p)

    # ---------------- 输出

    print("=" * 68)
    print("会议记录 App 静态校验")
    print("工程：%s" % p.root)
    print("文件：%d 个 XML，%d 个 Kotlin，%d 项资源定义"
          % (len(p.xml_files), len(p.kt_files), len(p.resources)))
    print("=" * 68)

    if infos:
        print("\n[信息]")
        for c, m in infos:
            print("  · [%s] %s" % (c, m))

    if warnings:
        print("\n[警告] %d 项" % len(warnings))
        for c, m in warnings:
            print("  ! [%s] %s" % (c, m))

    if errors:
        print("\n[错误] %d 项" % len(errors))
        for c, m in errors:
            print("  × [%s] %s" % (c, m))
        print("\n结果：未通过")
        return 1

    print("\n结果：全部检查通过 ✓ （这不等于能编译，只说明没有可静态发现的引用错误）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
