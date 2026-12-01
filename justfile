alias bk := build_ksud
alias by := build_yscore
alias bm := build_manager

build_ksud:
    cross build --target aarch64-linux-android --release -p ksud

build_yscore:
    cross build --target aarch64-linux-android --release -p yscore

build_manager: build_ksud build_yscore
    mkdir -p manager/app/src/main/jniLibs/arm64-v8a
    cp target/aarch64-linux-android/release/ksud manager/app/src/main/jniLibs/arm64-v8a/libysd.so
    cp target/aarch64-linux-android/release/libyscore.so manager/app/src/main/jniLibs/arm64-v8a/libyscore.so
    cd manager && ./gradlew aDebug

clippy:
    cargo fmt
    cross clippy --target aarch64-linux-android --release
