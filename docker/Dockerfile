# Reproducible Android build/test toolchain: JDK 21 + Android SDK 35. Nothing installed on the host.
# Build:  docker build -t localcaptions-build docker/
FROM eclipse-temurin:21-jdk-noble
ARG CMDLINE_TOOLS=commandlinetools-linux-17093898_latest.zip
ARG CMDLINE_TOOLS_SHA1=004febf4fc1c08a429c3a8bb9811ce5b48c69652
ENV ANDROID_HOME=/opt/android-sdk \
    GRADLE_USER_HOME=/gradle-cache \
    PATH=/opt/android-sdk/cmdline-tools/latest/bin:/opt/android-sdk/platform-tools:$PATH
RUN apt-get update && apt-get install -y --no-install-recommends unzip python3 git && rm -rf /var/lib/apt/lists/* \
 && curl -fsSL -o /tmp/ct.zip https://dl.google.com/android/repository/${CMDLINE_TOOLS} \
 && echo "${CMDLINE_TOOLS_SHA1}  /tmp/ct.zip" | sha1sum -c - \
 && mkdir -p ${ANDROID_HOME}/cmdline-tools && unzip -q /tmp/ct.zip -d ${ANDROID_HOME}/cmdline-tools \
 && mv ${ANDROID_HOME}/cmdline-tools/cmdline-tools ${ANDROID_HOME}/cmdline-tools/latest && rm /tmp/ct.zip \
 && yes | sdkmanager --licenses > /dev/null \
 && sdkmanager --install "platforms;android-35" "build-tools;35.0.0" "platform-tools" > /dev/null \
 && mkdir -p ${GRADLE_USER_HOME} && chmod 777 ${GRADLE_USER_HOME}
WORKDIR /src
