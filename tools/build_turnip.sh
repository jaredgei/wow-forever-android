#!/usr/bin/env bash
# Builds libvulkan_freedreno.so for the bundled Adreno 740/750 and 8xx drivers, with NDK r28c.
#   7xx: Mesa 26.3.3, unmodified. It has the KGSL sync and barycentric scheduler fixes.
#   8xx: whitebelyash/mesa-unified turnip/gen8 (V32) with those same fixes, from tools/patches.
# The Adreno 850 driver has its own script, build_turnip_a850.sh.
# Needs git, ninja, bison, flex, glslang-tools, patch and `pip install meson mako pyyaml packaging`.
# Usage: tools/build_turnip.sh <7xx|8xx> <android-ndk-r28c dir> <work dir>   (JOBS limits the parallel jobs)
set -euo pipefail
PATCHES="$(cd "$(dirname "$0")/patches" && pwd)"
BIN="$(cd "$2" && pwd)/toolchains/llvm/prebuilt/linux-x86_64/bin"
export PYTHONDONTWRITEBYTECODE=1
# The commit id pins the content, so a mirror of gitlab.freedesktop.org/mesa/mesa is as good as the original.
case "$1" in
    7xx) REPO=https://github.com/chaotic-cx/mesa-mirror COMMIT=fdf425f62482414d8de33b623f2519819b5cb6a0 ;;
    8xx) REPO=https://github.com/whitebelyash/mesa-unified COMMIT=9c7e022677dfa3abb356c2b6732cbd2e25783d01 ;;
    *) echo "7xx or 8xx" >&2; exit 1 ;;
esac
mkdir -p "$3"
cd "$3"
git init -q src
git -C src fetch -q --depth 1 "$REPO" "$COMMIT"
git -C src checkout -q "$COMMIT"
(
    cd src
    if [ "$1" = 8xx ]; then
        for p in kgsl-sync barycentric-waits; do patch -p1 -N --no-backup-if-mismatch < "$PATCHES/turnip-8xx-$p.patch"; done
    fi
    # The NDK build uses Mesa's Android stub headers, whose buffer_handle_t doesn't match these uses.
    sed -i 's/typedef const native_handle_t\* buffer_handle_t;/typedef void\* buffer_handle_t;/g' include/android_stub/cutils/native_handle.h
    sed -i 's/, hnd->handle/, (void \*)hnd->handle/g' src/util/u_gralloc/u_gralloc_fallback.c
    sed -i -E 's/([a-z_]+)->handle->/((const native_handle_t *)\1->handle)->/g' src/vulkan/runtime/vk_android.c
)

cat > cross.txt <<EOF
[binaries]
ar = '$BIN/llvm-ar'
c = ['$BIN/aarch64-linux-android34-clang', '-Wno-error', '-Wno-incompatible-pointer-types', '-Wno-incompatible-pointer-types-discards-qualifiers']
cpp = ['$BIN/aarch64-linux-android34-clang++', '-fno-exceptions', '-fno-unwind-tables', '-fno-asynchronous-unwind-tables', '-Wno-error']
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
    -Dplatform-sdk-version=36 -Dandroid-stub=true -Dgallium-drivers= -Dvulkan-drivers=freedreno -Dvulkan-beta=true \
    -Dvideo-codecs= -Dfreedreno-kmds=kgsl -Db_lto=false -Dstrip=true -Dandroid-libbacktrace=disabled -Dllvm=disabled \
    -Dxmlconfig=disabled -Dzstd=disabled -Degl=disabled -Dopengl=false -Dgles1=disabled -Dgles2=disabled \
    -Dglx=disabled -Dgbm=disabled
ninja -C build ${JOBS:+-j "$JOBS"} src/freedreno/vulkan/libvulkan_freedreno.so
"$BIN/llvm-strip" --strip-unneeded -o libvulkan_freedreno.so build/src/freedreno/vulkan/libvulkan_freedreno.so
