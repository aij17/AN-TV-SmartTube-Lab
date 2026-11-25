/* AN TV experiment: normalized periodic-Hann STFT matching PcmMath/PyTorch. */
#include <jni.h>
#include <math.h>
#include <stdlib.h>
#define HOP 256
static void fft(float *re,float *im,int n,int inverse){
 for(int i=1,j=0;i<n;i++){int bit=n>>1;for(;j&bit;bit>>=1)j^=bit;j^=bit;if(i<j){float t=re[i];re[i]=re[j];re[j]=t;t=im[i];im[i]=im[j];im[j]=t;}}
 for(int len=2;len<=n;len<<=1){double angle=(inverse?2:-2)*M_PI/len,wr0=cos(angle),wi0=sin(angle);
  for(int i=0;i<n;i+=len){double wr=1,wi=0;for(int j=0;j<len/2;j++){int a=i+j,b=a+len/2;double tr=re[b]*wr-im[b]*wi,ti=re[b]*wi+im[b]*wr;float ar=re[a],ai=im[a];re[a]=ar+tr;im[a]=ai+ti;re[b]=ar-tr;im[b]=ai-ti;double next=wr*wr0-wi*wi0;wi=wr*wi0+wi*wr0;wr=next;}}}
 if(inverse)for(int i=0;i<n;i++){re[i]/=n;im[i]/=n;}
}
static int reflect(int i,int length){while(i<0||i>=length){if(i<0)i=-i;if(i>=length)i=2*length-2-i;}return i;}
static void oom(JNIEnv *e){(*e)->ThrowNew(e,(*e)->FindClass(e,"java/lang/OutOfMemoryError"),"Native DSP allocation failed");}
JNIEXPORT jobjectArray JNICALL Java_com_liskovsoft_smartyoutubetv2_common_exoplayer_musiclab_NativeDsp_spectrum(JNIEnv *e,jclass cls,jfloatArray input,jint n){
 int length=(*e)->GetArrayLength(e,input),frames=1+length/HOP,bins=n/2+1,count=bins*frames;
 float *x=(*e)->GetFloatArrayElements(e,input,0),*r=malloc(n*4),*q=malloc(n*4),*win=malloc(n*4),*real=malloc(count*4),*imag=malloc(count*4);
 if(!x||!r||!q||!win||!real||!imag){free(r);free(q);free(win);free(real);free(imag);if(x)(*e)->ReleaseFloatArrayElements(e,input,x,JNI_ABORT);oom(e);return 0;}
 for(int i=0;i<n;i++)win[i]=.5-.5*cos(2*M_PI*i/n);float scale=1/sqrt(n);
 for(int t=0;t<frames;t++){for(int i=0;i<n;i++){r[i]=x[reflect(t*HOP+i-n/2,length)]*win[i];q[i]=0;}fft(r,q,n,0);for(int f=0;f<bins;f++){real[f*frames+t]=r[f]*scale;imag[f*frames+t]=q[f]*scale;}}
 jfloatArray a=(*e)->NewFloatArray(e,count),b=(*e)->NewFloatArray(e,count);if(a&&b){(*e)->SetFloatArrayRegion(e,a,0,count,real);(*e)->SetFloatArrayRegion(e,b,0,count,imag);}free(r);free(q);free(win);free(real);free(imag);(*e)->ReleaseFloatArrayElements(e,input,x,JNI_ABORT);
 if(!a||!b)return 0;jobjectArray out=(*e)->NewObjectArray(e,2,(*e)->FindClass(e,"[F"),0);if(out){(*e)->SetObjectArrayElement(e,out,0,a);(*e)->SetObjectArrayElement(e,out,1,b);}return out;
}
JNIEXPORT jfloatArray JNICALL Java_com_liskovsoft_smartyoutubetv2_common_exoplayer_musiclab_NativeDsp_inverse(JNIEnv *e,jclass cls,jfloatArray real,jfloatArray imag,jfloatArray mask,jint n,jint length){
 int frames=1+length/HOP,bins=n/2+1,count=bins*frames;
 if((*e)->GetArrayLength(e,mask)!=count){(*e)->ThrowNew(e,(*e)->FindClass(e,"java/lang/IllegalArgumentException"),"Mask shape mismatch");return 0;}
 float *re=(*e)->GetFloatArrayElements(e,real,0),*im=(*e)->GetFloatArrayElements(e,imag,0),*m=(*e)->GetFloatArrayElements(e,mask,0),*r=malloc(n*4),*q=malloc(n*4),*win=malloc(n*4),*out=calloc(length+n,4),*weight=calloc(length+n,4);
 if(!re||!im||!m||!r||!q||!win||!out||!weight){oom(e);goto cleanup;}
 for(int i=0;i<n;i++)win[i]=.5-.5*cos(2*M_PI*i/n);float scale=sqrt(n);
 for(int t=0;t<frames;t++){for(int f=0;f<bins;f++){int i=f*frames+t;r[f]=re[i]*m[i];q[f]=im[i]*m[i];}for(int f=bins;f<n;f++){r[f]=r[n-f];q[f]=-q[n-f];}fft(r,q,n,1);for(int i=0;i<n;i++){out[t*HOP+i]+=r[i]*scale*win[i];weight[t*HOP+i]+=win[i]*win[i];}}
 for(int i=0;i<length;i++)out[i]=weight[i+n/2]>1e-8?out[i+n/2]/weight[i+n/2]:0;
 cleanup:;
 jfloatArray result=0;if(!(*e)->ExceptionCheck(e)){result=(*e)->NewFloatArray(e,length);if(result)(*e)->SetFloatArrayRegion(e,result,0,length,out);}
 if(re)(*e)->ReleaseFloatArrayElements(e,real,re,JNI_ABORT);if(im)(*e)->ReleaseFloatArrayElements(e,imag,im,JNI_ABORT);if(m)(*e)->ReleaseFloatArrayElements(e,mask,m,JNI_ABORT);free(r);free(q);free(win);free(out);free(weight);return result;
}
