"""Build native DSP from source; requires Android NDK 28.2.13676358."""
from pathlib import Path
import os, subprocess, sys
root=Path(__file__).resolve().parents[1]
ndk=Path(os.environ['ANDROID_NDK_HOME'])
clang=next((ndk/'toolchains/llvm/prebuilt').glob('*/bin/clang'))
for abi,target in [('arm64-v8a','aarch64-linux-android26'),('armeabi-v7a','armv7a-linux-androideabi26'),('x86','i686-linux-android26'),('x86_64','x86_64-linux-android26')]:
 out=root/'common/src/main/jniLibs'/abi/'libantv_music_dsp.so';out.parent.mkdir(parents=True,exist_ok=True)
 subprocess.run([str(clang),'--target='+target,'-O3','-shared','-fPIC','-Wl,-z,max-page-size=16384',str(root/'common/src/main/cpp/musiclab_dsp.c'),'-lm','-o',str(out)],check=True)
