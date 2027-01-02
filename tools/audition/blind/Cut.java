import com.music.bitchord.djmix.analysis.*;import com.music.bitchord.djmix.analysis.cli.*;import java.io.*;import java.util.*;
/** Cut ID START END [START END...] : separated voice, bass and drums of parts of ID.wav (seconds). */
public class Cut{public static void main(String[] a)throws Exception{var r=WavReader.INSTANCE;var p=r.readStereoWav(new File(a[0]+".wav"));
try(var e=new StemSeparatorJvm(new File(System.getenv("W")+"/chop/scnet.int8.onnx"),2)){for(int j=1;j<a.length;j+=2){int s=Integer.parseInt(a[j]),n=Integer.parseInt(a[j+1]);var m=e.separateWindow(p,s*48000,Math.min(n*48000,p.getFrames()));
for(String k:List.of("VOCALS","BASS","DRUMS"))r.writeStereoPcm(new File("parts/"+a[0].substring(4)+"."+s+"."+k),m.get(k));System.out.println("done "+a[0]+" "+s);}}}}
