#!/usr/bin/env python3
"""Send a Firebase Cloud Messaging test to one DrawLife Android installation."""

import argparse
from contextlib import closing
from http.client import HTTPException, HTTPSConnection
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile


PACKAGE_NAME = "com.test.test20261120drawlife"
CONFIG = Path(__file__).resolve().parents[1] / "app" / "google-services.json"


def firebase_target():
    try:
        config = json.loads(CONFIG.read_text(encoding="utf-8"))
        project = config["project_info"]["project_id"]
        app_ids = {
            client["client_info"]["mobilesdk_app_id"]
            for client in config["client"]
            if client["client_info"].get("android_client_info", {}).get("package_name") == PACKAGE_NAME
        }
    except (OSError, KeyError, TypeError, AttributeError, ValueError):
        raise SystemExit("无法读取 app/google-services.json 中的 Firebase 项目配置。")
    if not app_ids or not isinstance(project, str):
        raise SystemExit("Firebase 配置与当前 Android 应用不匹配。")
    if not re.fullmatch(r"[a-z][a-z0-9-]{0,29}", project):
        raise SystemExit("Firebase 项目 ID 格式无效。")
    return project, app_ids


def access_token(project):
    credential_file = os.environ.get("GOOGLE_APPLICATION_CREDENTIALS")
    key = Path.home() / ".config" / "drawlife-fcm" / project / "serviceAccountKey.json"
    if credential_file:
        key = Path(credential_file).expanduser()
    if credential_file or key.exists():
        try:
            from google.auth.exceptions import GoogleAuthError
            from google.auth.transport.requests import Request
            from google.oauth2.service_account import Credentials
        except ImportError:
            raise SystemExit("请先安装发送器依赖：python3 -m pip install -r tools/requirements.txt")

        try:
            info = json.loads(key.read_text(encoding="utf-8"))
            if (
                not isinstance(info, dict)
                or info.get("type") != "service_account"
                or info.get("project_id") != project
                or info.get("token_uri") != "https://oauth2.googleapis.com/token"
            ):
                raise SystemExit("服务账号密钥与目标 Firebase 项目或 Google OAuth 端点不匹配。")
            credentials = Credentials.from_service_account_info(
                info, scopes=["https://www.googleapis.com/auth/firebase.messaging"]
            )
            credentials.refresh(Request())
            return credentials.token
        except (OSError, ValueError, GoogleAuthError):
            raise SystemExit("服务账号认证失败，请检查密钥、网络连接和系统时间。")

    token = os.environ.get("FCM_ACCESS_TOKEN", "").strip()
    if not token:
        try:
            token = subprocess.check_output(
                ["gcloud", "auth", "application-default", "print-access-token"],
                stderr=subprocess.DEVNULL,
                text=True,
                timeout=30,
            ).strip()
        except (OSError, subprocess.SubprocessError):
            raise SystemExit(
                "没有可用的服务端 OAuth 凭据。请提供 FCM_ACCESS_TOKEN，"
                "或先完成 gcloud auth application-default login。"
            )
    if not re.fullmatch(r"[A-Za-z0-9._~+/=-]+", token):
        raise SystemExit("服务端 OAuth Access Token 格式无效。")
    return token


def device_registration(project, app_ids, serial):
    if not re.fullmatch(r"[a-zA-Z0-9._:-]{1,128}", serial):
        raise SystemExit("ADB 设备序列号无效。")
    try:
        result = subprocess.run(
            ["adb", "-s", serial, "exec-out", "run-as", PACKAGE_NAME,
             "cat", "no_backup/drawlife-fcm-registration.json"],
            capture_output=True, text=True, timeout=10,
        )
        if result.returncode:
            raise ValueError
        snapshot = json.loads(result.stdout)
    except (ValueError, OSError, subprocess.TimeoutExpired):
        raise SystemExit(f"无法从 {serial} 读取 Token。请连接该设备，打开已配置 Firebase 的 Debug 版并联网。")

    if (not isinstance(snapshot, dict) or snapshot.get("package_name") != PACKAGE_NAME
            or snapshot.get("project_id") != project or snapshot.get("app_id") not in app_ids
            or not isinstance(snapshot.get("token"), str) or not re.fullmatch(r"\S+", snapshot["token"])):
        raise SystemExit("设备 Token 与当前 Firebase 应用不匹配或内容无效。")
    return snapshot


def save_registration(snapshot, project, serial):
    cache = Path.home() / ".config" / "drawlife-fcm" / project / f"registration-token-{serial}.json"
    cache.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
    with tempfile.NamedTemporaryFile(mode="w", dir=cache.parent, delete=False) as tmp:
        try:
            json.dump(snapshot, tmp)
            tmp.flush()
            os.replace(tmp.name, cache)
        finally:
            Path(tmp.name).unlink(missing_ok=True)
    print(f"已从 {serial} 同步 Token 到 {cache}")


def make_payload(args, token):
    message = {
        "token": token,
        "android": {
            "priority": args.priority.upper(),
            "restricted_package_name": PACKAGE_NAME,
        },
    }
    if args.mode == "notification":
        message["notification"] = {"title": args.title, "body": args.body}
    else:
        message["data"] = {"test_value": args.value}
    return {"validate_only": args.validate_only, "message": message}


def send(project, oauth_token, payload):
    headers = {
        "Authorization": f"Bearer {oauth_token}",
        "Content-Type": "application/json; charset=utf-8",
    }
    try:
        with closing(HTTPSConnection("fcm.googleapis.com", timeout=20)) as connection:
            connection.request(
                "POST",
                f"/v1/projects/{project}/messages:send",
                body=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
                headers=headers,
            )
            with connection.getresponse() as response:
                status = response.status
                if status == 200:
                    # message ID 可与手机收到的 RemoteMessage.messageId 对照。
                    try:
                        name = json.loads(response.read(8192)).get("name", "")
                    except (ValueError, AttributeError):
                        name = ""
                    prefix = f"projects/{project}/messages/"
                    if isinstance(name, str) and name.startswith(prefix):
                        message_id = name[len(prefix):]
                        if re.fullmatch(r"[A-Za-z0-9:_%~.-]{1,512}", message_id):
                            return message_id
                    return None
                try:
                    error = json.loads(response.read(8192)).get("error", {})
                    error_code = next(
                        (item["errorCode"] for item in error.get("details", [])
                         if isinstance(item, dict) and
                         item.get("@type") == "type.googleapis.com/google.firebase.fcm.v1.FcmError" and
                         isinstance(item.get("errorCode"), str)),
                        error.get("status", ""),
                    )
                except (ValueError, AttributeError, TypeError):
                    error_code = ""
    except (OSError, HTTPException):
        raise SystemExit("无法连接 FCM HTTP v1，或未收到响应。请先确认设备是否已收到消息。")
    if status != 200:
        hint = {
            400: "检查通知内容和设备注册 Token。",
            401: "获取新的服务端 OAuth Access Token。",
            403: "检查 FCM API 是否启用，以及发送账号是否有 cloudmessaging.messages.create 权限。",
            404: "检查所选项目，打开目标应用刷新注册 Token 后重试。",
        }.get(status, "稍后检查 FCM 服务状态。")
        reason = f" ({error_code})" if isinstance(error_code, str) and re.fullmatch(r"[A-Z_]{1,60}", error_code) else ""
        raise SystemExit(f"FCM HTTP {status}{reason}。{hint}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--validate-only", action="store_true", help="让 FCM 校验请求而不投递")
    parser.add_argument("--serial", default="emulator-5554", help="同步 Token 的 ADB 设备，默认 emulator-5554")
    commands = parser.add_subparsers(dest="mode", required=True)
    commands.add_parser("sync-token", help="仅同步当前设备的注册 Token 到 Mac")
    notice = commands.add_parser("notification", help="发送可见的通知")
    notice.add_argument("--title", default="DrawLife FCM 测试")
    notice.add_argument("--body", default="这是一条服务端发送的测试通知。")
    data = commands.add_parser("data", help="发送纯数据，测试客户端的优先级与展示逻辑")
    data.add_argument("--value", default="drawlife-fcm-test")
    for command in (notice, data):
        command.add_argument(
            "--priority", choices=("normal", "high"), default="normal",
            help="Android 消息投递优先级（默认 normal）",
        )
    args = parser.parse_args()

    project, app_ids = firebase_target()
    snapshot = device_registration(project, app_ids, args.serial)
    if args.mode == "sync-token":
        save_registration(snapshot, project, args.serial)
        return
    oauth_token = access_token(project)
    payload = make_payload(args, snapshot["token"])
    message_id = send(project, oauth_token, payload)
    if args.validate_only:
        print("FCM 校验通过，未投递消息。")
    else:
        print(f"FCM 已接受发往 {args.serial} 的 {args.mode} 消息，申请优先级为 {args.priority}。")
        if message_id:
            print(f"FCM message ID: {message_id}")


if __name__ == "__main__":
    main()
