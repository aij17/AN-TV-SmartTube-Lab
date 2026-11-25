package com.liskovsoft.smartyoutubetv2.common.exoplayer.musiclab;
public final class NativeDsp {
 static final boolean AVAILABLE;
 static {boolean ok;try{System.loadLibrary("antv_music_dsp");ok=true;}catch(UnsatisfiedLinkError e){ok=false;}AVAILABLE=ok;}
 static native float[][] spectrum(float[] input,int size);
 static native float[] inverse(float[] real,float[] imag,float[] mask,int size,int length);
}
