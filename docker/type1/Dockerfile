# The image Type1 runs APKs in: upstream's release image with this fork's runtime, a Chromium for WebViews and a shell
# user of its own (docs/type1.md). It builds from the repository alone, on any PC with Docker (amd64):
#   docker build -t type1-apksim -f docker/type1/Dockerfile https://github.com/jihoonth/apksim.git#COMMIT
# For APKs that only have arm64 libraries, on an amd64 PC (Docker Desktop runs arm64 images under qemu):
#   docker build -t type1-apksim-arm64 --platform linux/arm64 -f docker/type1/Dockerfile https://github.com/jihoonth/apksim.git#COMMIT
# Not for publishing: Chrome for Testing is downloaded from Google at build time and its terms are Google's.
# Java only, the same for either CPU: built on this PC's own.
FROM --platform=$BUILDPLATFORM eclipse-temurin:24-jdk AS build
RUN apt-get update -q && apt-get install -y -q --no-install-recommends curl zip unzip git python3 && rm -rf /var/lib/apt/lists/*
WORKDIR /src
RUN curl -fsSL -o /train.apk https://github.com/aglose/apksim/releases/download/v0.105.0/apksim-testapp-0.105.0.apk && \
    echo "10e79a171ec55b17f290c121a999b86c59830226226ad74cd58d58a0813faabe  /train.apk" | sha256sum -c -
# A layer of its own, so a change of the code does not fetch the libraries again (Maven Central answers 429 to that).
COPY settings.gradle.kts build.gradle.kts ./
COPY testapks/composeapp/gradlew testapks/composeapp/
COPY testapks/composeapp/gradle testapks/composeapp/gradle/
RUN for t in 0 30 90; do sleep $t; testapks/composeapp/gradlew -q --no-daemon -p "$PWD" deps --console=plain && break; done && ls work/lib/*.jar > /dev/null && \
    for a in work/lib/*.aar; do [ ! -e "$a" ] || unzip -p "$a" classes.jar > "${a%.aar}.jar"; done
COPY . .
RUN TRAIN_APK=/train.apk bash docker/type1/build.sh /

FROM --platform=linux/amd64 ghcr.io/aglose/apksim:0.105.0@sha256:a924d853dabf2c4419ee0344f6b1b4c117133fa615ea4ffffd34535b02300f10 AS chromium
ARG CHROMIUM=159.0.8154.112
ARG CHROMIUM_SHA256=698e182d4e1144476a76e1453057a7cd8b4a5532270ff8813942df620b02a802
RUN apt-get update -q && apt-get install -y -q --no-install-recommends curl unzip && \
    curl -fsSL -o /tmp/c.zip "https://storage.googleapis.com/chrome-for-testing-public/$CHROMIUM/linux64/chrome-headless-shell-linux64.zip" && \
    echo "$CHROMIUM_SHA256  /tmp/c.zip" | sha256sum -c - && cd /opt && unzip -q /tmp/c.zip && mv chrome-headless-shell-linux64 chromium

FROM --platform=linux/amd64 ghcr.io/aglose/apksim:0.105.0@sha256:a924d853dabf2c4419ee0344f6b1b4c117133fa615ea4ffffd34535b02300f10 AS base-amd64
RUN apt-get update -q && apt-get install -y -q --no-install-recommends libnss3 libnspr4 libatk1.0-0 libatk-bridge2.0-0 libdbus-1-3 \
      libxkbcommon0 libasound2t64 libgbm1 libxcomposite1 libxdamage1 libxfixes3 libxrandr2 libcairo2 libpango-1.0-0 libcups2t64 fontconfig && \
    rm -rf /var/lib/apt/lists/* && mkdir -p /usr/share/fonts && ln -s /opt/apksim/work/runtime/fonts /usr/share/fonts/android && fc-cache -f

# WebView's Chromium stays amd64, with its libraries beside arm64's: this PC's kernel runs it as it is, without qemu.
FROM --platform=linux/arm64 ghcr.io/aglose/apksim:0.105.0@sha256:a924d853dabf2c4419ee0344f6b1b4c117133fa615ea4ffffd34535b02300f10 AS base-arm64
COPY --from=base-amd64 /usr/lib/x86_64-linux-gnu /usr/lib/x86_64-linux-gnu
COPY --from=base-amd64 /usr/lib64/ld-linux-x86-64.so.2 /usr/lib64/ld-linux-x86-64.so.2
COPY --from=base-amd64 /etc/fonts /etc/fonts
COPY --from=base-amd64 /var/cache/fontconfig /var/cache/fontconfig
RUN ln -s usr/lib64 /lib64 && mkdir -p /usr/share/fonts && ln -s /opt/apksim/work/runtime/fonts /usr/share/fonts/android

FROM base-$TARGETARCH
COPY --from=chromium /opt/chromium /opt/chromium
RUN userdel ubuntu 2>/dev/null; groupadd -g 2000 shell && useradd -u 2000 -g 2000 -d / -s /system/bin/sh shell && \
    groupadd -g 10100 app && useradd -u 10100 -g 10100 -m -d /home/app -s /system/bin/sh app
RUN mkdir -p /run/apksim/app /system/bin /data/data /data/user/0 /data/local /data/misc /storage/emulated /storage/self /work && \
    ln -s /usr/bin/bash /system/bin/sh && \
    for c in am pm cmd content input wm settings dumpsys logcat log screencap screenrecord uiautomator getprop setprop monkey svc run-as hook apksim ps pidof; do \
      ln -s /opt/type1/device-command.py /system/bin/$c; done && \
    ln -s /storage/emulated/0 /sdcard && ln -s /storage/emulated/0 /storage/self/primary && ln -s /storage/emulated/0 /mnt/sdcard && \
    chown 10100:10100 /data/data /data/user/0 /data/local /data/misc /storage/emulated /work /run/apksim/app && chmod 711 /data/data /data/user/0 /data/misc
COPY --from=build /work/apksim.jar /opt/apksim/work/apksim.jar
COPY --from=build /work/android-all-flat.jar /opt/apksim/work/runtime/android-all-flat.jar
COPY --from=build /work/train.apk /tmp/train.apk
# The startup cache is the jar's, so it is made anew. The app writes below work/, as its own user.
RUN rm -f /opt/apksim/work/app.aot* && APKSIM_APK_AOT=0 /opt/apksim/scripts/train.sh /tmp/train.apk && \
    find /opt/apksim/work/cache -mindepth 1 -maxdepth 1 ! -name framework -exec rm -rf {} + && \
    rm -rf /tmp/train.apk /opt/apksim/work/tmp/* /opt/apksim/work/train-*.log /opt/apksim/work/app.aotconf && \
    cp /opt/apksim/work/release /opt/apksim/work/app.aot.release && chown 10100:10100 /opt/apksim/work && chown -R 10100:10100 /opt/apksim/work/cache /opt/apksim/work/tmp
COPY --chmod=755 docker/type1/supervisor.py docker/type1/device-command.py /opt/type1/
WORKDIR /work
EXPOSE 5555
ENTRYPOINT ["/usr/bin/python3", "-I", "/opt/type1/supervisor.py"]
