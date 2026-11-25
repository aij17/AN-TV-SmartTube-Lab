"""Reproducible MRX music-subtraction test; never changes device audio."""
import argparse, json, time
from pathlib import Path
import numpy as np
import soundfile as sf
import torch
import onnxruntime as ort

def score(x, ref):
    x, ref = x.astype(np.float64), ref.astype(np.float64)
    x -= x.mean(); ref -= ref.mean()
    target = ref * (np.dot(x, ref) / (np.dot(ref, ref) + 1e-12))
    return float(10*np.log10((np.dot(target,target)+1e-12)/(np.sum((x-target)**2)+1e-12)))

def main():
    p=argparse.ArgumentParser();p.add_argument('--model',required=True);p.add_argument('--input',required=True);p.add_argument('--output',required=True);p.add_argument('--reference');a=p.parse_args()
    torch.set_num_threads(4)
    opt=ort.SessionOptions();opt.intra_op_num_threads=4;opt.inter_op_num_threads=1
    sess=ort.InferenceSession(a.model,opt,providers=['CPUExecutionProvider'])
    x,sr=sf.read(a.input,dtype='float32',always_2d=True)
    assert sr==44100
    x=x.T; chunk=132300;hop=66150
    result=np.zeros_like(x);weights=np.zeros(x.shape[1],np.float32);times=[]
    started=time.perf_counter()
    for start in range(0,x.shape[1],hop):
        count=min(chunk,x.shape[1]-start)
        seg=np.pad(x[:,start:start+count],((0,0),(0,chunk-count)))
        mid=seg.mean(0);rms=float(np.sqrt(np.mean(mid.astype(np.float64)**2)))
        gain=10**((-27-(20*np.log10(max(rms,1e-10))-.691))/20)
        specs={};feeds={}
        for n in (1024,2048,8192):
            spec=torch.stft(torch.from_numpy((seg*gain).astype(np.float32)),n,256,window=torch.hann_window(n),normalized=True,return_complex=True)
            specs[n]=spec;feeds[f'mag_{n}']=spec.mean(0,keepdim=True).abs().numpy()
        t=time.perf_counter(); masks=sess.run(None,feeds);times.append(time.perf_counter()-t)
        music=np.zeros_like(seg)
        for n,mask in zip((1024,2048,8192),masks):
            music+=torch.istft(specs[n]*torch.from_numpy(mask[:,0]),n,256,window=torch.hann_window(n),normalized=True,length=chunk).numpy()/gain
        clean=(seg-music)[:,:count]
        w=np.ones(chunk,np.float32);w[:hop]=np.linspace(0,1,hop);w[hop:]=np.linspace(1,0,chunk-hop)
        if start==0:w[:hop]=1
        if start+count==x.shape[1]:w[count//2:count]=1
        result[:,start:start+count]+=clean*w[:count];weights[start:start+count]+=w[:count]
        print(f'{start/sr:.1f}s: {times[-1]:.3f}s',flush=True)
    result/=np.maximum(weights,1e-8)
    dest=Path(a.output);dest.mkdir(parents=True,exist_ok=True)
    sf.write(dest/'after-float.wav',result.T,sr,subtype='FLOAT')
    gain=min(1,.98/max(float(np.abs(x).max()),float(np.abs(result).max()),1e-9))
    sf.write(dest/'before-listen.wav',(x*gain).T,sr);sf.write(dest/'after-listen.wav',(result*gain).T,sr)
    report={'model':'MRX music branch; original minus estimated music','seconds':x.shape[1]/sr,'network_seconds':times,'total_seconds':time.perf_counter()-started,'paired_listening_gain':gain,'peak_before':float(np.abs(x).max()),'peak_after':float(np.abs(result).max()),'loudness_normalization':'RMS fallback to -27 dB; no output boost'}
    if a.reference:
        ref,rs=sf.read(a.reference,dtype='float32');assert rs==sr
        report['si_sdr_before_db']=score(x.mean(0),ref);report['si_sdr_after_db']=score(result.mean(0),ref)
    (dest/'report.json').write_text(json.dumps(report,indent=2))
    print(json.dumps(report,indent=2))
if __name__=='__main__':main()
