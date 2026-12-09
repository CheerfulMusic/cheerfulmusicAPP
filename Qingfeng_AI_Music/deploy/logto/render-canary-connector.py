#!/usr/bin/env python3
"""Prepare an operator-only Logto 1.45.0 connector config without contacting production."""

import argparse
import json
import os
from pathlib import Path
import re


def smtp(host, sender, secret):
    subjects = {
        "Register": "Your Cheerful Music verification code",
        "SignIn": "Cheerful Music 登录验证码",
        "ForgotPassword": "Cheerful Music 密码重置验证码",
        "Generic": "Cheerful Music 验证码",
    }
    return {
        "host": host,
        "port": 465,
        "secure": True,
        "tls": {"rejectUnauthorized": True},
        "auth": {"user": sender, "pass": secret},
        "fromEmail": sender,
        "logger": False,
        "debug": False,
        "disableFileAccess": True,
        "disableUrlAccess": True,
        "connectionTimeout": 5000,
        "greetingTimeout": 5000,
        "socketTimeout": 10000,
        "templates": [
            {
                "usageType": usage,
                "contentType": "text/plain",
                "subject": subject,
                "content": (
                    "Your Cheerful Music verification code is {{code}}. Do not share this code with anyone."
                    if usage == "Register"
                    else "你的 Cheerful Music 验证码为 {{code}}。请勿向他人提供此验证码。"
                ),
            }
            for usage, subject in subjects.items()
        ],
    }


def qq_smtp(sender, secret):
    if not re.fullmatch(r"[A-Za-z0-9._+-]+@qq\.com", sender, re.IGNORECASE):
        raise ValueError("Enter the approved QQ sender address")
    return smtp("smtp.qq.com", sender, secret)


def directmail_smtp(sender, secret):
    if not re.fullmatch(r"[A-Za-z0-9._+-]+@login\.cheerfulmusic\.com", sender, re.IGNORECASE):
        raise ValueError("Use the verified DirectMail login sender address")
    return smtp("smtpdm.aliyun.com", sender, secret)

def google(client_id, secret):
    if not re.fullmatch(r"[A-Za-z0-9_-]+\.apps\.googleusercontent\.com", client_id):
        raise ValueError("Use the site's existing Google OAuth client ID")
    return {"clientId": client_id, "clientSecret": secret}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    connectors = {"directmail-smtp": directmail_smtp, "qq-smtp": qq_smtp, "google": google}
    parser.add_argument("connector", choices=connectors)
    parser.add_argument("--identity", required=True, help="Verified sender address or current Google OAuth client ID")
    parser.add_argument("--secret-file", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    try:
        source = args.secret_file.resolve(strict=True)
        directory = args.output.parent.resolve(strict=True)
        if any((parent / ".git").exists() for parent in (directory, *directory.parents, *source.parents)):
            raise ValueError("Keep credentials and rendered config outside Git worktrees")
        if not source.is_file() or source.stat().st_mode & 0o077 or directory.stat().st_mode & 0o077:
            raise ValueError("Use a private secret file (0600) and a private output directory (0700)")
        secret = source.read_text(encoding="utf-8").strip()
        if not secret or any(char.isspace() for char in secret):
            raise ValueError("The secret file must contain one nonempty credential")
        config = connectors[args.connector](args.identity, secret)
        output = directory / args.output.name
        with os.fdopen(os.open(output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as file:
            json.dump(config, file, ensure_ascii=False, indent=2)
            file.write("\n")
    except (OSError, ValueError) as error:
        parser.exit(2, f"{error if type(error) is ValueError else 'Cannot read or exclusively create private configuration'}\n")


if __name__ == "__main__":
    main()
