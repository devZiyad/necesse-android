#!/usr/bin/env python3
"""Sign in to Steam by QR code and test Valve's Android steamclient on the phone over adb.

The sign-in token goes from Valve straight to the probe's stdin. It is never printed or saved here,
and the probe's folder on the phone (which caches the login) is deleted afterwards.
"""
import base64, hashlib, io, json, os, pathlib, re, subprocess, sys, time, urllib.parse, urllib.request, zipfile

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parent
LIBS = ROOT / "downloads/steamandroid"
API = "https://api.steampowered.com/IAuthenticationService/%s/v1/"
CDN = "https://client-update.steamstatic.com/"
# Pinned: probe.cpp depends on this exact build's method positions.
ZIP = "bins_androidarm64_linuxarm64.zip.b83d740e75ef35b3a332102d697871c9a2c7cb50"
SDK = pathlib.Path(os.environ.get("ANDROID_HOME") or pathlib.Path.home() / "Android/Sdk")
NDK = SDK / "ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin"
R = "/data/local/tmp/steamprobe"


def adb(*args, **kw):
    return subprocess.run(["adb", *args], check=True, **kw)


def fetch():
    if (LIBS / "libsteamclient.so").exists():
        return
    print("Downloading Valve's Android client libraries...")
    data = urllib.request.urlopen(CDN + ZIP).read()
    if hashlib.sha1(data).hexdigest() != ZIP.rsplit(".", 1)[1]:
        sys.exit("download does not match the pinned hash")
    LIBS.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        for n in z.namelist():
            if n.startswith("androidarm64/") and n.endswith(".so"):
                (LIBS / os.path.basename(n)).write_bytes(z.read(n))


def push():
    probe = LIBS / "probe"
    subprocess.run([NDK / "aarch64-linux-android29-clang++", HERE / "probe.cpp", "-O1",
                    "-static-libstdc++", "-o", probe, "-ldl"], check=True)
    api = ROOT / "downloads/steamsdk165/sdk/redistributable_bin/androidarm64/libsteam_api.so"
    # No steam_appid.txt: the host must connect before an app ID is set (probe.cpp sets it for the game).
    adb("shell", f"mkdir -p {R}/home")
    adb("push", probe, *LIBS.glob("*.so"), api, R + "/", stdout=subprocess.DEVNULL)
    adb("shell", f"chmod 700 {R} && chmod +x {R}/probe && cat /system/etc/security/cacerts/* > {R}/cacert.pem")


def call(method, **params):
    body = urllib.parse.urlencode({"input_json": json.dumps(params)}).encode()
    with urllib.request.urlopen(API % method, body, timeout=30) as r:
        return json.load(r)["response"]


def show(url):
    print("\033[2J\033[H", end="", flush=True)
    subprocess.run(["qrencode", "-t", "ANSIUTF8", url], check=True)
    print("Scan with the Steam mobile app (Steam Guard tab > Scan a QR code), then approve.")


def sign_in():
    device = {"device_friendly_name": "Necesse on Android", "platform_type": 1}  # 1 = Steam client
    s = call("BeginAuthSessionViaQR", device_friendly_name=device["device_friendly_name"],
             platform_type=1, device_details=device)
    client_id, url = s["client_id"], s["challenge_url"]
    show(url)
    deadline = time.time() + 180
    while time.time() < deadline:
        time.sleep(s.get("interval", 5))
        p = call("PollAuthSessionStatus", client_id=client_id, request_id=s["request_id"])
        if p.get("refresh_token"):
            token = p["refresh_token"]
            payload = token.split(".")[1]
            steamid = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))["sub"]
            return token, p["account_name"], steamid
        client_id = p.get("new_client_id", client_id)
        if p.get("new_challenge_url"):
            show(p["new_challenge_url"])
    sys.exit("timed out waiting for approval")


def main():
    fetch()
    push()
    try:
        login = "%s %s %s\n" % sign_in()
        print("Signed in. Running on the phone...")
        out = adb("shell", f"cd {R} && STEAM_SSL_CERT_FILE={R}/cacert.pem HOME={R}/home "
                  f"LD_LIBRARY_PATH={R} timeout 120 ./probe 2>&1; echo exit=$?",
                  input=login.encode(), stdout=subprocess.PIPE).stdout.decode(errors="replace")
        noise = r"src/\S+ \(\d+\) : Assertion Failed: (ReadHardwareMacAddress[^\n]*?Android|Failed to load \"libSDL3\.so\")\n?"
        report = re.sub(noise, "", out)
        log = subprocess.run(["adb", "shell", f"tail -20 {R}/home/Steam/logs/connection_log.txt"],
                             capture_output=True, text=True).stdout
        # keep account identifiers out of the saved report
        report = re.sub(r"\[U:1:\d+\]|7656119\d{10}", "<id>", report + "--- connection log ---\n" + log)
        account = login.split()[1]
        report = report.replace(account, "<account>")
        (ROOT / "logs").mkdir(exist_ok=True)
        (ROOT / "logs/steam-login-test.txt").write_text(report)
        print(report)
    finally:
        subprocess.run(["adb", "shell", f"rm -rf {R}"])


if __name__ == "__main__":
    main()
