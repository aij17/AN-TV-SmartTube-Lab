import com.liskovsoft.smartyoutubetv2.common.exoplayer.musiclab.PcmMath;
import java.util.*;
public class DspCheck { public static void main(String[] args) {
 float[] x=new float[132300];Random rng=new Random(17);for(int i=0;i<x.length;i++)x[i]=(float)(rng.nextGaussian()*.1);
 for(int n:new int[]{1024,2048,8192}){PcmMath.Spectrum s=new PcmMath.Spectrum(x,n);float[] mask=new float[s.re.length];Arrays.fill(mask,1);float[] y=s.maskedInverse(mask);double error=0;for(int i=0;i<x.length;i++)error=Math.max(error,Math.abs(y[i]-x[i]));if(error>1e-5)throw new AssertionError(n+" error="+error);System.out.println(n+" max_error="+error);}
}}
