import base64
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

ROOT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
DIST_DIR = os.path.join(ROOT_DIR, "dist")

SKIP_DIRS = {".git", "dist", "node_modules", "build", ".gradle", "__pycache__"}


def github_api(method: str, url: str, token: str, payload=None):
    headers = {
        "Authorization": f"Bearer {token}",
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "SimBridge-Builder",
    }
    data = None
    if payload is not None:
        data = json.dumps(payload).encode("utf-8")
        headers["Content-Type"] = "application/json"

    for attempt in range(4):
        try:
            req = urllib.request.Request(url, data=data, headers=headers, method=method)
            with urllib.request.urlopen(req, timeout=60) as resp:
                raw = resp.read()
                return json.loads(raw.decode("utf-8")) if raw else {}
        except urllib.error.HTTPError as e:
            if e.code in (400, 429, 500, 502, 503, 504) and attempt < 3:
                time.sleep(2 * (attempt + 1))
                continue
            raise
        except Exception:
            if attempt < 3:
                time.sleep(2 * (attempt + 1))
                continue
            raise


def collect_project_files():
    files = []
    for dirpath, dirnames, filenames in os.walk(ROOT_DIR):
        dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
        for fname in filenames:
            if fname.endswith(".bat") or fname.endswith(".pyc"):
                continue
            full = os.path.join(dirpath, fname)
            rel = os.path.relpath(full, ROOT_DIR).replace("\\", "/")
            files.append((rel, full))
    return files


def ensure_repo(token: str, repo_name: str):
    user = github_api("GET", "https://api.github.com/user", token)
    owner = user["login"]
    try:
        repo = github_api("GET", f"https://api.github.com/repos/{owner}/{repo_name}", token)
        print(f"[+] مخزن موجود پیدا شد: {repo['html_url']}")
    except urllib.error.HTTPError as e:
        if e.code == 404:
            print(f"[*] در حال ساخت مخزن خصوصی جدید '{repo_name}' در گیت‌هاب شما...")
            repo = github_api(
                "POST",
                "https://api.github.com/user/repos",
                token,
                {"name": repo_name, "private": False, "auto_init": True},
            )
            time.sleep(3)
            print(f"[+] مخزن ساخته شد: {repo['html_url']}")
        else:
            raise
    return owner, repo["default_branch"] or "main", repo["html_url"]


def push_all_files(token: str, owner: str, repo: str, branch: str):
    files = collect_project_files()
    print(f"[*] در حال آپلود {len(files)} فایل پروژه (شامل کدهای iOS، اندروید و پایپ‌لاین مک اپل)...")

    ref_data = github_api("GET", f"https://api.github.com/repos/{owner}/{repo}/git/ref/heads/{branch}", token)
    latest_commit_sha = ref_data["object"]["sha"]
    commit_data = github_api("GET", f"https://api.github.com/repos/{owner}/{repo}/git/commits/{latest_commit_sha}", token)
    base_tree_sha = commit_data["tree"]["sha"]

    tree_items = []
    for rel_path, full_path in files:
        with open(full_path, "rb") as f:
            b64_content = base64.b64encode(f.read()).decode("ascii")
        blob = github_api(
            "POST",
            f"https://api.github.com/repos/{owner}/{repo}/git/blobs",
            token,
            {"content": b64_content, "encoding": "base64"},
        )
        tree_items.append({
            "path": rel_path,
            "mode": "100644",
            "type": "blob",
            "sha": blob["sha"],
        })

    new_tree = github_api(
        "POST",
        f"https://api.github.com/repos/{owner}/{repo}/git/trees",
        token,
        {"base_tree": base_tree_sha, "tree": tree_items},
    )
    new_commit = github_api(
        "POST",
        f"https://api.github.com/repos/{owner}/{repo}/git/commits",
        token,
        {
            "message": "Build SimBridge iOS IPA & Android APK",
            "tree": new_tree["sha"],
            "parents": [latest_commit_sha],
        },
    )
    github_api(
        "PATCH",
        f"https://api.github.com/repos/{owner}/{repo}/git/refs/heads/{branch}",
        token,
        {"sha": new_commit["sha"], "force": True},
    )
    print("[+] آپلود کامل شد! سرور مک گیت‌هاب شروع به کامپایل فایل .ipa کرد...")


def wait_and_download_artifacts(token: str, owner: str, repo: str):
    time.sleep(8)
    print("[*] منتظر تکمیل کامپایل Xcode روی سرور مک (معمولاً ۳ تا ۵ دقیقه)...")
    while True:
        runs = github_api("GET", f"https://api.github.com/repos/{owner}/{repo}/actions/runs?per_page=1", token)
        items = runs.get("workflow_runs", [])
        if items:
            run = items[0]
            status = run["status"]
            conclusion = run.get("conclusion")
            print(f"    وضعیت بیلد: {status} {f'({conclusion})' if conclusion else ''}")
            if status == "completed":
                if conclusion != "success":
                    print(f"[!] بیلد با خطا مواجه شد. جزئیات را اینجا ببینید: {run['html_url']}")
                    return
                run_id = run["id"]
                break
        time.sleep(15)

    os.makedirs(DIST_DIR, exist_ok=True)
    artifacts = github_api("GET", f"https://api.github.com/repos/{owner}/{repo}/actions/runs/{run_id}/artifacts", token)
    for art in artifacts.get("artifacts", []):
        name = art["name"]
        dl_url = art["archive_download_url"]
        zip_path = os.path.join(DIST_DIR, f"{name}.zip")
        print(f"[*] در حال دانلود {name}...")
        # GitHub redirects artifact downloads to Azure Blob Storage; strip Authorization on cross-host redirect
        class NoAuthRedirectHandler(urllib.request.HTTPRedirectHandler):
            def redirect_request(self, req, fp, code, msg, headers, newurl):
                new_req = super().redirect_request(req, fp, code, msg, headers, newurl)
                if new_req and "github.com" not in urllib.parse.urlparse(newurl).netloc:
                    new_req.remove_header("Authorization")
                return new_req

        opener = urllib.request.build_opener(NoAuthRedirectHandler())
        req = urllib.request.Request(
            dl_url,
            headers={"Authorization": f"Bearer {token}", "User-Agent": "SimBridge-Builder"},
        )
        with opener.open(req, timeout=120) as resp, open(zip_path, "wb") as out:
            out.write(resp.read())
        with zipfile.ZipFile(zip_path, "r") as zf:
            zf.extractall(DIST_DIR)
        os.remove(zip_path)

    print("\n============================================================")
    print(f"[✓] فایل‌های آماده نصب (.ipa و .apk) در پوشه زیر ذخیره شدند:")
    print(f"    {DIST_DIR}")
    print(f"[✓] لینک دانلود مستقیم برای سافاری آیفون:")
    print(f"    https://github.com/{owner}/{repo}/releases/latest")
    print("============================================================")


def main():
    print("=== ساخت خودکار فایل نصبی آیفون (.ipa) و اندروید (.apk) ===")
    print("راهنما: از آدرس https://github.com/settings/tokens/new یک توکن Classic با تیک 'repo' و 'workflow' بسازید.\n")
    token = os.environ.get("GITHUB_TOKEN") or input("توکن گیت‌هاب (ghp_...) را وارد کنید: ").strip()
    if not token:
        print("توکن وارد نشد.")
        sys.exit(1)

    repo_name = os.environ.get("GITHUB_REPO") or input("نام مخزن گیت‌هاب [پیش‌فرض: simbridge-apps]: ").strip() or "simbridge-apps"
    try:
        owner, branch, html_url = ensure_repo(token, repo_name)
        push_all_files(token, owner, repo_name, branch)
        wait_and_download_artifacts(token, owner, repo_name)
    except urllib.error.HTTPError as e:
        body = e.read().decode("utf-8", errors="ignore")
        print(f"\n[!] خطای ارتباط با گیت‌هاب (کد {e.code}): {body}")
        print("[!] مطمئن شوید توکن شما از نوع Classic بوده و هر دو تیک 'repo' و 'workflow' را دارد.")
        sys.exit(1)


if __name__ == "__main__":
    main()
