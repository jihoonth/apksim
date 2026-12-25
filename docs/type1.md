# This fork: apksim for security checks (branch `type1`)

[Type1](https://github.com/jihoonth) runs the APK it examines here instead of in an emulator. The branch is cut from upstream's
release tag; upstream's own documentation applies, and what follows is what differs. All of it is for the Linux image
`docker/type1/Dockerfile` builds; without `APKSIM_HOST_SHELL` and `/opt/chromium` upstream's behaviour is unchanged.

```
docker build -t type1-apksim -f docker/type1/Dockerfile https://github.com/jihoonth/apksim.git#type1
docker run -d --init --cap-drop ALL --cap-add SETUID --cap-add SETGID --cap-add KILL --security-opt no-new-privileges \
  --memory 2g -p 127.0.0.1:5601:5555 --add-host host.docker.internal:host-gateway -v "$PWD/app.apk:/apk/app.apk:ro" \
  type1-apksim /apk/app.apk --network-host 10.0.2.2=host.docker.internal
adb connect 127.0.0.1:5601
```

The first argument is the APK; the rest are apksim's options.

| | upstream on Linux | here |
|---|---|---|
| `adb shell` | a small shell of apksim's own, answering as root: no pipes, variables or `sh -c` | the container's `sh` as uid 2000, exit statuses and separate errors (shell protocol v2) |
| the app's data folder | open to `adb shell` and `adb pull` | closed by its mode (the app is uid 10100); `run-as` for a debuggable app |
| `am start`, `startservice`, `broadcast` | reach every component | refuse what is not exported or needs a permission the shell lacks, in a device's words |
| `content` | none | query, insert, update, delete, call, read, write, gettype, with the same rules |
| WebView | a blank stand-in | a headless Chromium (`webview/ChromeWebView.java`), the page's texts in `uiautomator dump` too |
| the app crashes | the instance ends | the app ends and the device stays, its log too: `logcat -b crash`, `am start` again. Only an app that crashes as its process starts ends the container (exit 10) |
| changing methods as they run | none (Frida needs ART) | `adb shell hook ...` |

## hook

`hook classes [TEXT]`, `hook methods CLASS`, `hook trace CLASS[.METHOD]`, `hook return CLASS.METHOD VALUE`,
`hook arg CLASS.METHOD INDEX VALUE`, `hook log [SINCE]`, `hook list`, `hook remove ID|all`, `hook call CLASS.METHOD [ARG...]`,
`hook get|set CLASS.FIELD [VALUE]`. A name covers every overload. Not constructors, native methods or framework classes.

## What differs from a device still

- Everything upstream's limitations say: Android 17 (API 37) only, no Play Services, one app and one process.
- Native libraries: `lib/x86_64` in the amd64 image. An APK with only `lib/arm64-v8a` runs in the arm64 one
  (`docker build --platform linux/arm64`), which Docker Desktop on an amd64 PC translates with qemu: 15-45 s to the first
  screen, 0.6-0.9 GB, seconds per screen dump. WebView's Chromium stays amd64 there and runs untranslated. 32-bit
  libraries do not run in either.
- `pm clear` and `pm uninstall` (`adb uninstall`) stop the app and delete all its data, shared storage included; the app stays installed.
- These and `am force-stop` start the process over. In a line with pipes, variables or redirection it cannot (it says so): send it on a line of
  its own, or with plain commands before and after it.
- The shell's permissions are a rule (the platform's own, except `BIND_*`), not the list in com.android.shell's manifest.
- `ls`, `cat` and the like are GNU's, not toybox's. The app's kernel uid (10100) is not the one its PackageManager says.
- WebView: scrolling is the page's own (`getScrollY()` stays 0); no find, print, file chooser, saved state or message channels;
  cookies the app sets go to the page, those the page is given do not come back to CookieManager; DOM storage is always on; pages'
  traffic is not in `--network record`; a base URL of a scheme of the app's own has no origin.
- A certificate the app accepts (`SslErrorHandler.proceed`) counts until a page of another host is opened.

## Checks

`docker/type1/test/build-app.sh DIR` builds the probe app and `docker/type1/test/test.py` compares a running container with
what a device does.
