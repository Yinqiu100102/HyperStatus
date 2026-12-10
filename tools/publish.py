"""
一键发布：创建 GitHub 仓库 -> 推送 -> 创建 Release -> 上传 APK

用法：
    python tools/publish.py                    # token 从 GITHUB_TOKEN 读
    python tools/publish.py --repo HyperStatus
"""
import argparse
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
API = "https://api.github.com"


def api(method, path, token, payload=None, raw=None, content_type="application/json"):
    url = path if path.startswith("http") else API + path
    data = None
    if raw is not None:
        data = raw
    elif payload is not None:
        data = json.dumps(payload).encode("utf-8")

    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Authorization", "Bearer " + token)
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("X-GitHub-Api-Version", "2022-11-28")
    req.add_header("User-Agent", "HyperStatus-publish")
    if data is not None:
        req.add_header("Content-Type", content_type)

    try:
        with urllib.request.urlopen(req, timeout=120) as r:
            body = r.read()
            return json.loads(body) if body else {}
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", "replace")
        raise RuntimeError("HTTP %d %s\n%s" % (e.code, path, detail))


def git(*args):
    r = subprocess.run(["git"] + list(args), cwd=ROOT, capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError("git %s failed:\n%s\n%s" % (" ".join(args), r.stdout, r.stderr))
    return r.stdout


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--repo", default="HyperStatus")
    ap.add_argument("--token", default=os.environ.get("GITHUB_TOKEN", ""))
    ap.add_argument("--tag", default="")
    ap.add_argument("--apk", default="")
    ap.add_argument("--private", action="store_true")
    ap.add_argument(
        "--description",
        default="LSPosed module: status bar beautification — hide status bar icons "
                "and the launcher gesture pill",
    )
    args = ap.parse_args()

    token = args.token.strip()
    if not token:
        print("缺少 token：设 GITHUB_TOKEN 或传 --token")
        return 1

    # ---- 版本 ----
    gradle = (ROOT / "app" / "build.gradle.kts").read_text(encoding="utf-8")
    version = re.search(r'versionName\s*=\s*"([^"]+)"', gradle).group(1)
    tag = args.tag or ("v" + version)
    print("version:", version, " tag:", tag)

    # ---- APK ----
    if args.apk:
        apk = Path(args.apk)
    else:
        cands = sorted((ROOT / "build").glob("HyperStatus-*.apk"),
                       key=lambda p: p.stat().st_mtime, reverse=True)
        apk = cands[0] if cands else None
    if not apk or not apk.exists():
        print("找不到 APK，先跑 build.ps1")
        return 1
    print("apk:", apk, "(%.2f MB)" % (apk.stat().st_size / 1024 / 1024))

    # ---- 用户 ----
    me = api("GET", "/user", token)
    owner = me["login"]
    print("owner:", owner)

    # ---- 仓库 ----
    repo_path = "/repos/%s/%s" % (owner, args.repo)
    try:
        api("GET", repo_path, token)
        print("repo exists:", owner + "/" + args.repo)
    except RuntimeError as e:
        if "404" not in str(e):
            raise

        # 仓库不存在 -> 尝试创建；fine-grained token 常因缺 Administration 被 403
        print("repo not found, trying to create...")
        try:
            api("POST", "/user/repos", token, {
                "name": args.repo,
                "description": args.description,
                "private": bool(args.private),
                "has_issues": True,
                "has_wiki": False,
            })
            print("created:", owner + "/" + args.repo)
        except RuntimeError as ce:
            if "403" not in str(ce):
                raise
            print()
            print("=" * 62)
            print("token 缺少创建仓库的权限（fine-grained PAT 需要账户级 Administration）")
            print()
            print("两个办法，任选其一：")
            print()
            print("  A. 网页手动建一个空仓库（最快，30 秒）")
            print("     1) 打开 https://github.com/new")
            print("     2) Repository name 填: " + args.repo)
            print("     3) 不要勾 README / .gitignore / license（要空仓库）")
            print("     4) 点 Create repository")
            print("     5) 回来重跑这条命令即可")
            print()
            print("  B. 换一个 token")
            print("     classic token（ghp_...）勾选 repo 即可；")
            print("     或 fine-grained token 在 Account permissions 里加")
            print("     Administration: Read and write")
            print("=" * 62)
            return 2

    # ---- 推送 ----
    remote = "https://x-access-token:%s@github.com/%s/%s.git" % (token, owner, args.repo)
    remotes = git("remote").split()
    if "origin" in remotes:
        git("remote", "set-url", "origin", remote)
    else:
        git("remote", "add", "origin", remote)

    branch = subprocess.run(["git", "branch", "--show-current"], cwd=ROOT,
                            capture_output=True, text=True).stdout.strip() or "master"
    if branch != "main":
        git("branch", "-M", "main")
        branch = "main"

    print("pushing to", branch, "...")
    git("push", "-u", "origin", branch, "--force")
    print("pushed")

    # ---- Release ----
    release_body = "\n".join([
        "## HyperStatus " + version,
        "",
        "状态栏界面美化的 LSPosed 模块：隐藏状态栏图标，并隐藏桌面手势小横条。",
        "",
        "### 安装",
        "1. 安装 APK",
        "2. LSPosed 里启用模块，作用域勾选「系统界面」",
        "3. 重启系统界面（首页有按钮）",
        "",
        "包名 `btm.m.hyperstatus`，签名与旧版一致，可覆盖升级。",
    ])

    try:
        release = api("GET", "%s/releases/tags/%s" % (repo_path, tag), token)
        print("release exists:", tag)
    except RuntimeError as e:
        if "404" not in str(e):
            raise
        print("creating release", tag, "...")
        release = api("POST", repo_path + "/releases", token, {
            "tag_name": tag,
            "target_commitish": branch,
            "name": "HyperStatus " + version,
            "body": release_body,
            "draft": False,
            "prerelease": bool(re.search(r"rc|beta|alpha", version)),
        })
        print("release created")

    # ---- 上传 APK ----
    upload_base = release["upload_url"].split("{")[0]
    upload_url = upload_base + "?name=" + apk.name

    # 已存在同名资产则先删掉
    for asset in release.get("assets", []):
        if asset["name"] == apk.name:
            print("deleting old asset", apk.name)
            api("DELETE", "/repos/%s/%s/releases/assets/%d" % (owner, args.repo, asset["id"]), token)

    print("uploading", apk.name, "...")
    resp = api("POST", upload_url, token, raw=apk.read_bytes(),
               content_type="application/vnd.android.package-archive")
    print("uploaded:", resp["browser_download_url"])

    print()
    print("==== 完成 ====")
    print("repo:    https://github.com/%s/%s" % (owner, args.repo))
    print("release: https://github.com/%s/%s/releases/tag/%s" % (owner, args.repo, tag))
    print("apk:     " + resp["browser_download_url"])
    return 0


if __name__ == "__main__":
    sys.exit(main())
