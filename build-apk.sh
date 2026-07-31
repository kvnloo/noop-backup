#!/bin/bash
# Build script for NOOP Android APK
# This script builds a debug APK for testing Russian localization

set -e

echo "🚀 Building NOOP Android APK..."
echo "================================"

# Check if we're in the right directory
if [ ! -f "android/gradlew" ]; then
    echo "❌ Error: gradlew not found. Run this script from the NOOP root directory."
    exit 1
fi

# Make gradlew executable
chmod +x android/gradlew

# Navigate to android directory
cd android

# Build debug APK
echo "📦 Building debug APK..."
./gradlew assembleDebug

# Check if build was successful
if [ -f "app/build/outputs/apk/debug/app-debug.apk" ]; then
    echo ""
    echo "✅ Build successful!"
    echo "📍 APK location: $(pwd)/app/build/outputs/apk/debug/app-debug.apk"
    echo ""
    echo "📱 To install on device:"
    echo "   adb install app/build/outputs/apk/debug/app-debug.apk"
    echo ""
    echo "🌐 Test Russian localization:"
    echo "   1. Change Android system language to Russian"
    echo "   2. Restart NOOP app"
    echo "   3. Verify all translations"
else
    echo "❌ Build failed. Check the error messages above."
    exit 1
fi
