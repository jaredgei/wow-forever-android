#!/usr/bin/env bash
# How libvulkan_freedreno.so in turnip-banners-a8xx-20261223-r3-a845.zip was built (#103, #133): the A8xx recipe of
# The412Banner/Banners-Turnip v27.0.0-20261223-r3 (public patches on a pinned Mesa commit), built with NDK r28c.
# Needs git, ninja, bison, flex, glslang-tools, patch and `pip install meson mako pyyaml packaging`.
# Usage: tools/build_turnip_a850.sh <android-ndk-r28c dir> <work dir>
set -euo pipefail
BIN="$(cd "$1" && pwd)/toolchains/llvm/prebuilt/linux-x86_64/bin"
MESA=874418e5f76675444b6d3c9ef3fce68019c8a9fb
RECIPE=9b98f26410e7c003d7afb3b7f46482fd02740417
mkdir -p "$2"
cd "$2"
export EXTRA_PATCH=patches/a8xx_gen8.patch PYTHONDONTWRITEBYTECODE=1

fetch() { # dir url commit
    git init -q "$1"
    git -C "$1" fetch -q --depth 1 "$2" "$3"
    git -C "$1" checkout -q "$3"
}
# The commit id pins the content, so a mirror of gitlab.freedesktop.org/mesa/mesa is as good as the original.
fetch src https://github.com/chaotic-cx/mesa-mirror "$MESA"
fetch recipe https://github.com/The412Banner/Banners-Turnip "$RECIPE"

(
    cd src
    P=../recipe/patches
    bash $P/common/apply_common.sh .
    patch -p1 -N --fuzz=4 --no-backup-if-mismatch < "../recipe/$EXTRA_PATCH"
    for s in a825_entry a8xx_shared_mem a8xx_no_double_threadsize a850 one/malu; do python3 "$P/$s.py"; done
    # The Adreno 845 (#133) shares the 840's entry, as in the recipe's all-in-one driver (patches/one/one_fixes.py).
    sed -i 's/^\( *\)GPUId(chip_id=0xffff44050A31, name="Adreno (TM) 840"),$/\1GPUId(chip_id=0x44041430, name="Adreno (TM) 845"), # KGSL\n&/' \
        src/freedreno/common/freedreno_devices.py
    grep -q 'chip_id=0x44041430' src/freedreno/common/freedreno_devices.py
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
ninja -C build src/freedreno/vulkan/libvulkan_freedreno.so
"$BIN/llvm-strip" --strip-unneeded -o libvulkan_freedreno.so build/src/freedreno/vulkan/libvulkan_freedreno.so
