FROM ubuntu:22.04

# Set environment variables
ENV DEBIAN_FRONTEND=noninteractive \
    JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 \
    ANDROID_HOME=/root/android-sdk \
    PATH=$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH

# Install dependencies
RUN apt-get update && apt-get install -y \
    wget \
    unzip \
    git \
    openjdk-17-jdk \
    android-tools-adb \
    android-tools-fastboot \
    && rm -rf /var/lib/apt/lists/*

# Create directories
RUN mkdir -p $ANDROID_HOME/cmdline-tools

# Download and install Android SDK
RUN cd /tmp && \
    wget -q https://dl.google.com/android/repository/commandlinetools-linux-9477386_latest.zip && \
    unzip -q commandlinetools-linux-9477386_latest.zip && \
    mv cmdline-tools $ANDROID_HOME/cmdline-tools/latest && \
    rm commandlinetools-linux-9477386_latest.zip

# Accept SDK licenses
RUN mkdir -p ~/.android && touch ~/.android/repositories.cfg && \
    yes | sdkmanager --licenses

# Install SDK packages
RUN sdkmanager --install \
    "platforms;android-34" \
    "build-tools;34.0.0" \
    "platform-tools" \
    --sdk_root=$ANDROID_HOME

# Set working directory
WORKDIR /workspace

# Copy the project
COPY . .

# Make gradlew executable
RUN chmod +x android/gradlew

# Build the APK
RUN cd android && \
    ./gradlew assembleDebug

# Output the APK
RUN cp android/app/build/outputs/apk/debug/app-debug.apk /workspace/noop-debug.apk && \
    echo "✅ APK built successfully!" && \
    ls -lh /workspace/noop-debug.apk

# Default command
CMD ["/bin/bash"]
