# Build environment for NixOS without flakes. See "Building on NixOS" in README.md.
{ pkgs ? import <nixpkgs> { config = { allowUnfree = true; android_sdk.accept_license = true; }; } }:
let
  sdk = pkgs.androidenv.composeAndroidPackages {
    platformVersions = [ "35" ];
    buildToolsVersions = [ "34.0.0" "35.0.0" ];   # 34.0.0 is what AGP 8.7.3 asks for
    includeEmulator = false;
    includeSystemImages = false;
  };
  root = "${sdk.androidsdk}/libexec/android-sdk";
in pkgs.mkShell {
  packages = [ pkgs.jdk17 sdk.androidsdk pkgs.git ];
  ANDROID_HOME = root;
  ANDROID_SDK_ROOT = root;
  JAVA_HOME = pkgs.jdk17;
  # The plugin's own aapt2 is a prebuilt binary that cannot run on NixOS; use the one from the SDK package.
  GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${root}/build-tools/34.0.0/aapt2";
}
