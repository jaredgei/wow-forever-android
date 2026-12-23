#!/usr/bin/env bash
# How libvulkan_freedreno.so in turnip-ak-1.20-gs-rutabaga.zip was built (#128), from unmodified source.
# Needs git, ninja, bison, flex, glslang-tools and `pip install meson mako pyyaml packaging`.
# Usage: tools/build_turnip_rutabaga.sh <android-ndk-r28c dir> <work dir>
set -euo pipefail
BIN="$(cd "$1" && pwd)/toolchains/llvm/prebuilt/linux-x86_64/bin"
mkdir -p "$2"
cd "$2"

git clone --depth 1 --branch ak-turnip-1.20-gs-rutabaga https://github.com/aydar-kamaltdinov/mesa-unified src
test "$(git -C src rev-parse HEAD)" = cdfa618bd9f1abe0592a37e4b423e9336d972769

cat > cross.txt <<EOF
[binaries]
ar = '$BIN/llvm-ar'
c = ['$BIN/aarch64-linux-android35-clang']
cpp = ['$BIN/aarch64-linux-android35-clang++', '-fno-exceptions', '-fno-unwind-tables', '-fno-asynchronous-unwind-tables']
c_ld = 'lld'
cpp_ld = 'lld'
strip = '$BIN/llvm-strip'
pkg-config = ['/usr/bin/false']
[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'armv8'
endian = 'little'
[built-in options]
cpp_link_args = ['-static-libstdc++']
EOF

meson setup build src --cross-file cross.txt --wrap-mode=nodownload -Dbuildtype=release -Dplatforms=android \
    -Dplatform-sdk-version=35 -Dandroid-stub=true -Dgallium-drivers= -Dvulkan-drivers=freedreno \
    -Dfreedreno-kmds=kgsl -Db_lto=false -Dstrip=true -Dandroid-libbacktrace=disabled -Dllvm=disabled \
    -Dxmlconfig=disabled -Dzstd=disabled -Degl=disabled -Dopengl=false -Dgles1=disabled -Dgles2=disabled \
    -Dglx=disabled -Dgbm=disabled
ninja -C build src/freedreno/vulkan/libvulkan_freedreno.so
"$BIN/llvm-strip" --strip-unneeded -o libvulkan_freedreno.so build/src/freedreno/vulkan/libvulkan_freedreno.so
