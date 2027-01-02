import com.music.bitchord.djmix.core.planner.*;import com.music.bitchord.djmix.core.contracts.*;import java.nio.file.*;import java.util.*;import java.lang.reflect.*;
/** Opt OUT.json IN.json ENERGY TAG : every admitted candidate, each plan saved so one can be rendered. */
class Opt{static final kotlinx.serialization.json.Json J=kotlinx.serialization.json.JsonKt.Json(kotlinx.serialization.json.Json.Default,b->{b.setIgnoreUnknownKeys(true);b.setEncodeDefaults(true);return kotlin.Unit.INSTANCE;});
static TrackAnalysisV3 rd(String f)throws Exception{return J.decodeFromString(TrackAnalysisV3.Companion.serializer(),Files.readString(Path.of(f)));}
public static void main(String[] a)throws Exception{var r=Au.req(rd(a[0]),rd(a[1]),Integer.parseInt(a[2]),true);
Method g=null,s=null;for(var m:ClubEnginePlanner.class.getDeclaredMethods())if(m.getName().equals("generateCandidates$default")||m.getName().startsWith("generateCandidates")&&m.getName().endsWith("$default"))g=m;
var c=Class.forName("com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker");for(var m:c.getDeclaredMethods())if(m.getName().startsWith("scored")&&m.getName().endsWith("$default"))s=m;
g.setAccessible(true);s.setAccessible(true);var ci=c.getDeclaredField("INSTANCE");ci.setAccessible(true);
Object[] ga=new Object[g.getParameterCount()];ga[0]=ClubEnginePlanner.class.getDeclaredField("INSTANCE").get(null);ga[1]=r;ga[2]=BuiltInRecipeCatalog.INSTANCE.getEntries();int n=ga.length;int mask=0;for(int i=3;i<n-2;i++){ga[i]=g.getParameterTypes()[i]==boolean.class?(Object)false:null;mask|=1<<(i-1);}ga[n-2]=mask;
var port=(TransitionPortfolio)g.invoke(null,ga);
Object[] sa=new Object[s.getParameterCount()];sa[0]=ci.get(null);sa[1]=r;sa[2]=port.getCandidates();sa[3]=null;sa[4]=false;sa[5]=12;
var out=new StringBuilder();int k=0;for(var q:(List<kotlin.Pair<TransitionPlanV1,Object>>)s.invoke(null,sa)){var p=q.getFirst();var f=q.getSecond().getClass().getMethod("getParts");f.setAccessible(true);var v=(Map<String,Double>)f.invoke(q.getSecond());var t=q.getSecond().getClass().getMethod("getTotal");t.setAccessible(true);
Files.writeString(Path.of(a[3]+"-"+k+".plan"),J.encodeToString(TransitionPlanV1.Companion.serializer(),p));
double sw=p.getSwapDownbeatMs()-p.getFrozenExitMs();
out.append(String.format("%s-%d\t%s\t%s\ttot %.2f\tveto %.2f\tx%d e%d L%d\tA %.1f\tB %.1f\tbars %.1f (%.1f/%.1f)\tsing %.1f\tstems %d%n",a[3],k++,p.getChoreography().getTechnique(),p.getChoreography().getCraft()==null?"-":p.getChoreography().getCraft().getMove(),(Double)t.invoke(q.getSecond()),v.get("dualVocalCost"),p.getFrozenExitMs(),p.getFrozenEntryMs(),p.getOverlapDurationMs(),com.music.bitchord.djmix.core.planner.AcousticMixVerifierKt.outgoingRhythmAt(p,sw)/1000.,com.music.bitchord.djmix.core.planner.AcousticMixVerifierKt.incomingAt(p,sw)/1000.,v.get("bothAudibleBars"),v.get("beforeBars"),v.get("afterBars"),v.get("dualVocalClashSec"),p.getRequiredStems().size()));}
System.out.print(out);}}
