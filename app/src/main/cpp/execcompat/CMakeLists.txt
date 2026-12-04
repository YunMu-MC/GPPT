# LD_PRELOAD shim for the guest wine/box64 process.
#
# box64-39bit has PT_INTERP=/data/data/com.ugcc.gpt/l (the rootfs
# ld-linux-aarch64.so.1), i.e. it is a glibc aarch64 program, so this library is
# built without any runtime dependency: -nostdlib + raw syscalls only.
# That also keeps it loadable in a bionic process and inside the APK.
add_library(execcompat SHARED execcompat.c)

target_compile_options(execcompat PRIVATE
        -O2 -fPIC -ffreestanding -fno-builtin -fno-stack-protector -Wall -Wextra)
target_link_options(execcompat PRIVATE -nostdlib -Wl,--as-needed -Wl,--no-undefined -Wl,-z,defs)
set_target_properties(execcompat PROPERTIES
        OUTPUT_NAME execcompat
        PREFIX "lib"
        C_VISIBILITY_PRESET hidden)
