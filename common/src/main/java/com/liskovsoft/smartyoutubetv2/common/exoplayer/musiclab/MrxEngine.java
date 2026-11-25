package com.liskovsoft.smartyoutubetv2.common.exoplayer.musiclab;
import android.content.Context;
import ai.onnxruntime.*;
import java.io.*;
import java.nio.*;
import java.util.*;
/** Worker-thread only. Subtract estimated music; never gate the entire audio stream. */
public final class MrxEngine implements AutoCloseable {
 private final OrtEnvironment env=OrtEnvironment.getEnvironment();
 private final OrtSession session;
 public MrxEngine(Context c) throws Exception {
  byte[] model;try(InputStream in=c.getAssets().open("musiclab/mrx.ort");ByteArrayOutputStream b=new ByteArrayOutputStream()){byte[] block=new byte[65536];int n;while((n=in.read(block))!=-1)b.write(block,0,n);model=b.toByteArray();}
  try(OrtSession.SessionOptions opt=new OrtSession.SessionOptions()){opt.setIntraOpNumThreads(2);opt.setInterOpNumThreads(1);session=env.createSession(model,opt);}
 }
 public float[] process(float[] original,int channels,int rate) throws Exception {
  long t0=System.nanoTime(),t1=0,t2=0;
  float[] pcm=PcmMath.resample(original,channels,rate,44100);int length=pcm.length/channels;
  float[] mid=new float[length];for(int i=0;i<length;i++)for(int c=0;c<channels;c++)mid[i]+=pcm[i*channels+c]/channels;
  float gain=PcmMath.loudnessGain(mid);for(int i=0;i<length;i++)mid[i]*=gain;
  int[] sizes={1024,2048,8192};PcmMath.Spectrum[] spectra=new PcmMath.Spectrum[3];Map<String,OnnxTensor> inputs=new HashMap<>();
  float[][] masks=new float[3][];
  try {
   for(int j=0;j<3;j++){spectra[j]=new PcmMath.Spectrum(mid,sizes[j]);inputs.put("mag_"+sizes[j],OnnxTensor.createTensor(env,FloatBuffer.wrap(spectra[j].magnitude()),new long[]{1,spectra[j].bins,spectra[j].frames}));}
   t1=System.nanoTime();
   try(OrtSession.Result result=session.run(inputs)){for(int j=0;j<3;j++){FloatBuffer b=((OnnxTensor)result.get("mask_"+sizes[j]).get()).getFloatBuffer();masks[j]=new float[b.remaining()];b.get(masks[j]);}}
  }finally{for(OnnxTensor t:inputs.values())t.close();}
  t2=System.nanoTime();
  float[] music=new float[pcm.length];
  for(int c=0;c<channels;c++){
   float[] channel=new float[length];for(int i=0;i<length;i++)channel[i]=pcm[i*channels+c]*gain;
   for(int j=0;j<3;j++){
    PcmMath.Spectrum s=channels==1?spectra[j]:new PcmMath.Spectrum(channel,sizes[j]);
    float[] estimate=s.maskedInverse(masks[j]);for(int i=0;i<length;i++)music[i*channels+c]+=estimate[i]/gain;
   }
  }
  music=PcmMath.resample(music,channels,44100,rate);float[] clean=original.clone();
  for(int i=0;i<Math.min(clean.length,music.length);i++){float y=clean[i]-music[i];if(!Float.isFinite(y))throw new IOException("Non-finite MRX output");clean[i]=y;}
  android.util.Log.i("ANTV-MRX","native="+NativeDsp.AVAILABLE+" ch="+channels+" pre_ms="+(t1-t0)/1000000+" model_ms="+(t2-t1)/1000000+" post_ms="+(System.nanoTime()-t2)/1000000);
  return clean;
 }
 public void close() throws Exception {session.close();}
}
