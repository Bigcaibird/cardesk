#!/usr/bin/env python3
"""把一次发布推送到 CarDesk 交流反馈 QQ 群（第三百二十九轮）。

用户 2026-11-30 定下的规矩：**以后每次发布版本，同步在 QQ 群推送版本号与
release note**。推送写在 `tools/publish_r2.py` 上传并回读校验成功之后 ——
那一步才是「发布」（`tools/release.sh` 只负责在本机出包），所以只出包不上传
时不会打扰群。

推送走本机已经跑通的 DSH 投递接口（和 `qq-bug-intake` 的 Bug 状态同步同一条
通道），不新建机器人协议：

    POST http://127.0.0.1:49717/api/dsh-im/delivery/messages
    {"botId": "...", "targetId": "...", "text": "..."}

49717 是 `qq-bug-intake/dsh_im_relay.py` 的固定端口（launchd 登录项
`com.cardesk.dsh-im-relay` 常驻），它把请求转给 DSH 当前随机分配的端口 ——
DSH / Mac 重启后不用改这里，也不会再出现「Connection refused」。
转发器没起时，本脚本会复用 `qq-bug-intake/dsh_endpoint.py` 现场发现当前
DSH 端口（只读 GET 探活，不会发消息）。

配置在 `tools/qq-notify.json`（只有 endpoint / botId / targetId，不是密钥），
也可以用环境变量覆盖：CARDESK_QQ_ENDPOINT / CARDESK_QQ_BOT_ID /
CARDESK_QQ_TARGET_ID；`CARDESK_QQ_DISABLED=1` 相当于全局关掉。

用法：

    python3 tools/notify_release_qq.py --manifest dist/cardesk-latest-preview.json
    python3 tools/notify_release_qq.py --manifest dist/cardesk-latest.json --dry-run

退出码：0 = 已送达（或按配置跳过）；2 = 参数/配置有问题；3 = 投递失败
（调用方只当作警告，不影响已经完成的 R2 上传）。
"""
import argparse
import json
import os
import sys
import urllib.error
import urllib.request

# R2 的公开下载域名；清单里的 apk.url 是对象 key，拼在域名根后面
DEFAULT_BASE_URL = "https://file.chuxi.bid"
# 0 = 不截断更新说明。以前默认 1200，长 note 会被切掉再补一句「完整说明见弹窗」，
# 群里看到的更新内容是残缺的；现在完整发送，超出单条长度就分段。
DEFAULT_MAX_NOTES_CHARS = 0
# 单条消息字符上限（QQ 单条文本约 5000 字符，留足余量，按行边界切）
DEFAULT_CHUNK_CHARS = 1800
CONTACT_LINE = "Cardesk 交流反馈群：170220182"


def _script_dir():
    return os.path.dirname(os.path.abspath(__file__))


def _load_shared_endpoint_module():
    """复用 qq-bug-intake/dsh_endpoint.py：同一台机器上发布脚本与机器人共用一套端口发现。

    该模块不在（例如仓库被单独拷到别的机器）时返回 None，调用方退回
    「环境变量 → 配置 endpoint」的老逻辑，不影响出包与上传。
    """
    from pathlib import Path

    shared = Path(__file__).resolve().parents[2] / "qq-bug-intake"
    if not (shared / "dsh_endpoint.py").is_file():
        return None
    if str(shared) not in sys.path:
        sys.path.insert(0, str(shared))
    try:
        import dsh_endpoint  # type: ignore
    except Exception:  # noqa: BLE001 - 共享模块坏了也不该阻断发布
        return None
    return dsh_endpoint


THE_ENDPOINT_MODULE = _load_shared_endpoint_module()


def _sync_endpoint(cfg):
    """DSH 每次重启本机 Web 端口都会变；配置文件里写死的端口迟早失效。

    默认地址是固定端口转发器 `http://127.0.0.1:49717`（dsh_im_relay.py，
    launchd 常驻）。转发器没起时用共享模块现场发现 DSH 当前端口；
    在 DSH 里跑时 DSH_IM_ENDPOINT / DSH_WEB_URL 优先。
    """
    endpoint = str(cfg.get("endpoint") or "").strip()
    if THE_ENDPOINT_MODULE is None:
        web_url = str(os.environ.get("DSH_WEB_URL", "")).strip().rstrip("/")
        if web_url:
            cfg = dict(cfg)
            cfg["endpoint"] = f"{web_url}/api/dsh-im/delivery/messages"
        return cfg
    from pathlib import Path

    cache = Path(_script_dir()).parent / "build" / ".dsh-im-endpoint.json"
    try:
        resolved, source = THE_ENDPOINT_MODULE.resolve(
            configured=endpoint,
            cache_path=cache,
        )
    except Exception:  # noqa: BLE001 - 发现失败时保留原配置
        return cfg
    cfg = dict(cfg)
    if resolved:
        cfg["endpoint"] = resolved
    cfg["_endpointSource"] = source
    return cfg


def load_config(path=""):
    """读配置：--config → 环境变量 → tools/qq-notify.json；再用环境变量逐项覆盖。"""
    path = path or os.environ.get("CARDESK_QQ_CONFIG", "") or os.path.join(
        _script_dir(), "qq-notify.json"
    )
    cfg = {}
    if path and os.path.isfile(path):
        with open(path, "r", encoding="utf-8") as f:
            cfg = json.load(f) or {}
    overrides = {
        "endpoint": os.environ.get("CARDESK_QQ_ENDPOINT", ""),
        "botId": os.environ.get("CARDESK_QQ_BOT_ID", ""),
        "targetId": os.environ.get("CARDESK_QQ_TARGET_ID", ""),
    }
    for key, value in overrides.items():
        if value.strip():
            cfg[key] = value.strip()
    cfg["_path"] = path
    return _sync_endpoint(cfg)


def load_manifest(path):
    with open(path, "r", encoding="utf-8") as f:
        return json.load(f)


def _plain_notes(notes):
    """QQ 里不渲染 markdown：去掉行首的 # 号，免得满屏井号。

    清单里的 notes 首行固定是交流群号（make_manifest.py 加的），
    这里先摘掉 —— 群号放在消息末尾，不占「更新内容」的第一行。
    """
    text = (notes or "").strip()
    if text.startswith(CONTACT_LINE):
        text = text[len(CONTACT_LINE):].lstrip()
    lines = []
    for line in text.splitlines():
        stripped = line.lstrip()
        if stripped.startswith("#"):
            stripped = stripped.lstrip("#").strip()
        lines.append(stripped)
    return "\n".join(lines).strip()


def compose(manifest, channel="", base_url=DEFAULT_BASE_URL, max_notes_chars=DEFAULT_MAX_NOTES_CHARS):
    version = str(manifest.get("version") or "").strip() or "未知版本"
    code = manifest.get("versionCode")
    channel = (channel or manifest.get("channel") or "stable").strip()
    channel_label = "开发版" if channel == "preview" else "正式版"
    notes = _plain_notes(manifest.get("notes") or "")
    if not notes:
        notes = "（本次没有附加更新说明）"
    if max_notes_chars and len(notes) > max_notes_chars:
        notes = notes[:max_notes_chars].rstrip() + "\n…（完整说明见 App 更新弹窗）"

    apk = manifest.get("apk") or {}
    name = str(apk.get("name") or "").strip()
    url = str(apk.get("url") or "").strip()
    if url and not url.startswith(("http://", "https://")):
        url = base_url.rstrip("/") + "/" + url.lstrip("/")
    size = apk.get("size")
    sha = str(apk.get("sha256") or "")

    head = f"【CarDesk 新版本】{version}"
    if code:
        head += f"（{code}）"
    head += f"｜{channel_label}"

    lines = [head, "更新内容：", notes]

    info = []
    if name:
        info.append(f"安装包：{name}")
    if isinstance(size, int) and size > 0:
        info.append(f"大小：{size / (1024 * 1024):.2f} MB")
    if url:
        info.append(f"下载：{url}")
    if sha:
        info.append(f"SHA-256：{sha}")
    if info:
        lines.append("")
        lines.extend(info)

    if CONTACT_LINE not in notes:
        lines.extend(["", CONTACT_LINE])
    return "\n".join(lines).strip() + "\n"


def split_message(text, limit=DEFAULT_CHUNK_CHARS):
    """按行边界把一条消息切成多段，避免被 QQ 单条长度上限截断。

    只有单行本身就超过 limit 时，才在该行内部退到空白/标点处切。
    """
    text = str(text or "").rstrip("\n")
    if limit <= 0 or len(text) <= limit:
        return [text]
    parts = []
    current = ""
    for line in text.split("\n"):
        piece = line
        while len(piece) > limit:
            cut = max(piece.rfind(ch, 0, limit) for ch in " ，,、；;")
            if cut <= 0:
                cut = limit
            if current:
                parts.append(current)
                current = ""
            parts.append(piece[:cut].rstrip())
            piece = piece[cut:].lstrip()
        if not current:
            current = piece
        elif len(current) + 1 + len(piece) <= limit:
            current += "\n" + piece
        else:
            parts.append(current)
            current = piece
    if current:
        parts.append(current)
    return parts


def post_text(text, cfg):
    endpoint = str(cfg.get("endpoint") or "").strip()
    bot_id = str(cfg.get("botId") or "").strip()
    target_id = str(cfg.get("targetId") or "").strip()
    if not (endpoint and bot_id and target_id):
        return False, f"配置不完整（{cfg.get('_path') or '内置默认'}）：需要 endpoint / botId / targetId"
    body = json.dumps(
        {"botId": bot_id, "targetId": target_id, "text": text}, ensure_ascii=False
    ).encode("utf-8")
    request = urllib.request.Request(
        endpoint, data=body, method="POST", headers={"content-type": "application/json"}
    )
    try:
        timeout = float(cfg.get("timeoutSeconds") or 20)
    except (TypeError, ValueError):
        timeout = 20.0
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            raw = response.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", "replace").strip()[:300]
        return False, f"HTTP {exc.code} {detail}"
    except (urllib.error.URLError, OSError) as exc:
        return False, f"连不上本机投递接口（{endpoint}）：{exc}"
    try:
        payload = json.loads(raw or "{}")
    except json.JSONDecodeError:
        return False, f"响应不是 JSON：{raw[:200]}"
    if isinstance(payload, dict) and payload.get("error"):
        err = payload["error"]
        if isinstance(err, dict):
            detail = err.get("details") or err.get("message") or ""
            return False, f"{err.get('code', 'delivery-failed')}: {detail}".strip()
        return False, str(err)[:300]
    return True, raw.strip()[:200]


def main():
    ap = argparse.ArgumentParser(description="把一次发布推送到 CarDesk 交流反馈 QQ 群")
    ap.add_argument("--manifest", required=True, help="R2 更新清单 JSON（version/notes/apk）")
    ap.add_argument("--config", default="", help="配置文件（默认 tools/qq-notify.json）")
    ap.add_argument("--channel", default="", help="通道（默认取清单里的 channel）")
    ap.add_argument("--base-url", default=DEFAULT_BASE_URL, help="下载域名根，用来补全 apk.url")
    ap.add_argument("--max-notes-chars", type=int, default=DEFAULT_MAX_NOTES_CHARS,
                    help=f"更新说明最多字符数（默认 {DEFAULT_MAX_NOTES_CHARS} = 完整发送；刻意截断才给正数）")
    ap.add_argument("--chunk-chars", type=int, default=DEFAULT_CHUNK_CHARS,
                    help=f"单条消息字符上限，超出按行自动分段（默认 {DEFAULT_CHUNK_CHARS}，0 = 不分段）")
    ap.add_argument("--dry-run", action="store_true", help="只打印要发的内容，不真的发")
    ap.add_argument("--quiet", action="store_true", help="成功时不打印消息正文")
    args = ap.parse_args()

    if not os.path.isfile(args.manifest):
        sys.exit(f"清单不存在：{args.manifest}")
    try:
        manifest = load_manifest(args.manifest)
    except (OSError, json.JSONDecodeError) as exc:
        sys.exit(f"清单读不了：{exc}")
    if not isinstance(manifest, dict):
        sys.exit(f"清单格式不对：{args.manifest}")

    text = compose(manifest, args.channel, args.base_url, args.max_notes_chars)
    if args.dry_run or not args.quiet:
        print(text, end="" if args.dry_run else "\n")

    if args.dry_run:
        print("== [dry-run] 没有发送。")
        return 0

    cfg = load_config(args.config)
    if str(os.environ.get("CARDESK_QQ_DISABLED", "")).strip() in ("1", "true", "yes") or cfg.get("enabled") is False:
        print("== 已按配置跳过 QQ 群推送（CARDESK_QQ_DISABLED / enabled=false）。")
        return 0

    chunks = split_message(text, args.chunk_chars)
    total = len(chunks)
    for index, chunk in enumerate(chunks, 1):
        body = f"（{index}/{total}）\n{chunk}" if total > 1 else chunk
        ok, detail = post_text(body, cfg)
        if not ok:
            where = f"第 {index}/{total} 段：" if total > 1 else ""
            print(f"!! QQ 群推送失败：{where}{detail}", file=sys.stderr)
            return 3
        if total > 1 and not args.quiet:
            print(f"== 已送达第 {index}/{total} 段")
    if not args.quiet:
        print(f"== QQ 群推送成功：{'共 %d 段' % total if total > 1 else (detail or 'ok')}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
