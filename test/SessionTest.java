package app.geminixnc;
import java.util.*;
/** Fake earbuds; compares traffic with bytes captured from the Devialet app. Run: java -ea app.geminixnc.SessionTest */
public class SessionTest {
    static String hex(byte[] v){StringBuilder s=new StringBuilder();for(byte b:v)s.append(String.format("%02x",b));return s.toString();}
    static class Fake implements Session.Link, Session.Host {
        Map<Integer,byte[]> bands=new HashMap<>(); int idx,mode=2,apply; List<String> wire=new ArrayList<>(),notes=new ArrayList<>();
        int[] batt={100,100,24},seen={-9,-9,-9,-9}; int refuseBatt=-1,caseBits=2;
        int slow,modeReads,pendingMode=-1,changed=-9; boolean notifyMode;   // slow: reads that still show the old mode after a write
        ArrayDeque<Runnable> q=new ArrayDeque<>(); Session s; int refuseGain=-1,gainWrites; boolean refuseMode; boolean ignore; int modeRep=-9,modeAsk=-9; String prob; int idles;
        Fake(){for(int i=0;i<6;i++)bands.put(Eq.HZ[i],Eq.encode(i,Eq.PRESETS[2][i]));}
        public boolean write(UUID c,byte[] v){String n=c.toString().substring(4,8);wire.add(n+"="+hex(v));int st=0;
            if(c.equals(Session.MODE)){if(refuseMode)st=3;else if(slow>0)pendingMode=v[0];else mode=v[0];}else if(c.equals(Session.INDEX))idx=v[0];else if(c.equals(Session.APPLY))apply=v[0];
            else if(gainWrites++==refuseGain)st=3;else if(!ignore)bands.put((v[2]&255)|(v[3]&255)<<8,v);
            final int f=st;q.add(()->s.onWrite(c,f));return true;}
        public boolean read(UUID c){
            if(c.equals(Session.MODE)){modeReads++;if(pendingMode>=0&&modeReads>slow){mode=pendingMode;pendingMode=-1;}
                final byte[] v={(byte)mode};q.add(()->s.onRead(c,0,v));
                if(notifyMode&&pendingMode>=0&&modeReads==2){final byte[] n={(byte)pendingMode};mode=pendingMode;pendingMode=-1;q.add(()->s.onNotify(Session.SERVICE,Session.MODE,n));}
                return true;}
            byte[] v=bands.get(Eq.HZ[idx]);q.add(()->s.onRead(c,0,v));return true;}
        int part(UUID svc){for(int i=0;i<3;i++)if(Session.PARTS[i].equals(svc))return i;throw new AssertionError("unknown service");}
        public boolean read(UUID svc,UUID c){int p=c.equals(Session.CASE_STATUS)?3:part(svc);wire.add("batt"+p);
            if(p==3){q.add(()->s.onRead(c,0,new byte[]{(byte)caseBits}));return true;}
            if(p==refuseBatt)q.add(()->s.onRead(c,2,null));else q.add(()->s.onRead(c,0,new byte[]{(byte)batt[p]}));return true;}
        public boolean subscribe(UUID svc,UUID c){if(c.equals(Session.MODE)){wire.add("subMode");q.add(()->s.onDescriptorWrite(c,0));return true;}
            int p=c.equals(Session.CASE_STATUS)?3:part(svc);wire.add("sub"+p);if(p==2)return false;q.add(()->s.onDescriptorWrite(c,0));return true;}
        public void battery(int p,int l){seen[p]=l;}
        void run(){while(!q.isEmpty())q.poll().run();}
        public void note(String n){notes.add(n);} public void started(){} public void modeResult(int a,int r){modeAsk=a;modeRep=r;} public void modeChanged(int r){changed=r;} public void eqChanged(){}
        public void eqProblem(String w){prob=w;} public void idle(){idles++;} public void broken(String w){throw new RuntimeException(w);}
    }
    static Fake go(boolean tx){Fake f=new Fake();f.s=new Session(f,f,true,tx);return f;}
    static void ck(boolean b,String m){if(!b)throw new AssertionError(m);System.out.println("ok  "+m);}
    public static void main(String[] a){
        String[] cap={"00005000 00007d00 00009001 0000e204 0000a00f 0000401f","00005000 80027d00 00049001 0004e204 0000a00f 0000401f","00055000 00047d00 80029001 80ffe204 0001a00f 00ff401f","00005000 00007d00 00009001 00ffe204 0001a00f 8005401f","80055000 00ff7d00 00ff9001 00fee204 00ffa00f 8005401f","80fe5000 00047d00 80029001 80fee204 8000a00f 8001401f"};
        for(int p=0;p<6;p++){StringBuilder s=new StringBuilder();for(int i=0;i<6;i++)s.append(i>0?" ":"").append(hex(Eq.encode(i,Eq.PRESETS[p][i])));ck(s.toString().equals(cap[p]),"preset bytes match capture: "+Eq.NAMES[p]);}
        ck(hex(Eq.encode(0,-6)).equals("00fa5000")&&hex(Eq.encode(5,99)).equals("0006401f"),"limits match capture and clamp");
        for(int i=0;i<6;i++)for(int k=0;k<=24;k++)if(Eq.decode(i,Eq.encode(i,(k-12)/2f))!=(k-12)/2f)throw new AssertionError();
        Fake f=go(false);f.s.readMode();f.s.loadEq();f.run();
        ck(f.mode==2&&f.modeRep==2&&f.modeAsk==-1&&f.s.eqKnown&&Eq.same(f.s.target,Eq.PRESETS[2]),"open: reads mode (Transparency) and EQ (Bass), changes nothing");
        ck(f.wire.toString().equals("[subMode, da10=00, da10=01, da10=02, da10=03, da10=04, da10=05]"),"open: subscribes to mode changes, otherwise writes only the read cursor");
        f.wire.clear();f.s.setMode(1);f.run();ck(f.wire.toString().equals("[da03=01]")&&f.mode==1&&f.modeRep==1&&f.modeAsk==1,"tap: sets Off and confirms it");
        f.wire.clear();f.s.setAll(Eq.PRESETS[1]);f.run();
        ck(String.join(" ",f.wire.subList(0,8)).equals("da0b=01 da05=00005000 da05=80027d00 da05=00049001 da05=0004e204 da05=0000a00f da05=0000401f da0b=00"),"preset: same eight writes as Devialet app");
        ck(f.prob==null&&!f.s.busy()&&f.mode==1,"preset: confirmed, still Off");
        f.wire.clear();f.s.setBand(3,-2.5f);f.run();ck(f.wire.toString().equals("[da05=80fde204, da10=03]"),"slider: one write plus read-back");
        f=go(false);f.s.setAll(Eq.PRESETS[4]);ck(f.wire.isEmpty(),"no EQ write before EQ was read");
        f=go(false);f.s.loadEq();f.run();f.s.setAll(Eq.PRESETS[3]);f.s.setAll(Eq.PRESETS[4]);f.s.setBand(0,1);f.run();
        ck(Eq.decode(0,f.bands.get(80))==1&&Eq.decode(5,f.bands.get(8000))==5.5f&&f.apply==0,"quick taps: last one wins");
        f=go(false);f.s.loadEq();f.run();f.refuseGain=2;f.s.setAll(Eq.PRESETS[4]);f.run();ck(f.apply==0&&!f.s.txOpen&&f.prob!=null&&!f.s.busy(),"refused mid-preset: update is closed, no loop");
        f=go(true);f.apply=1;f.s.setMode(1);f.run();ck(f.wire.get(0).equals("da0b=00")&&f.apply==0&&f.mode==1,"dropped mid-preset: closed first on reconnect");
        f=go(false);f.s.loadEq();f.run();f.ignore=true;f.s.setBand(1,-3);f.run();ck(f.prob!=null&&f.s.target[1]==4&&!f.s.busy(),"ignored change: reported, slider returns to real value");
        f=go(false);f.refuseMode=true;f.s.setMode(1);f.run();ck(f.modeAsk==1&&f.modeRep==-1&&!f.s.busy(),"refused mode write: reported against the asked mode");
        f=go(false);f.s.readMode();f.s.watchBattery(true,true,true);f.s.loadEq();f.run();
        ck(f.seen[0]==100&&f.seen[1]==100&&f.seen[2]==24&&f.seen[3]==2&&f.s.eqKnown,"battery: left, right, case and case status read, then EQ");
        ck(String.join(" ",f.wire).equals("subMode batt0 sub0 batt1 sub1 batt2 sub2 batt3 sub3 da10=00 da10=01 da10=02 da10=03 da10=04 da10=05"),"battery: reads and subscribes before the EQ; a missing subscription is skipped");
        f=go(false);f.refuseBatt=1;f.s.watchBattery(true,true,false);f.s.loadEq();f.run();
        ck(f.seen[0]==100&&f.seen[1]==-1&&f.seen[2]==-1&&f.seen[3]==-1&&f.s.eqKnown&&!f.s.busy(),"battery: refused or absent part reads N/A, EQ still loads");
        f=go(false);f.s.onNotify(Session.PARTS[2],Session.CASE_STATUS,new byte[]{(byte)0x13});ck(f.seen[3]==0x13,"battery: case status notification is passed through");
        f=go(false);f.slow=5;f.s.setMode(1);f.run();ck(f.modeRep==1&&f.modeAsk==1&&f.modeReads==6&&f.wire.toString().equals("[subMode, da03=01]"),"slow apply: readback retried until the earbuds show the new mode, one write only");
        f=go(false);f.slow=5;f.notifyMode=true;f.s.setMode(1);f.run();ck(f.modeRep==1&&f.modeReads<=3&&!f.s.busy(),"notification confirms the mode and stops the retries");
        f=go(false);f.slow=999;f.s.setMode(1);f.run();ck(f.modeRep==2&&f.modeAsk==1&&f.modeReads==Session.MODE_RETRIES+1&&!f.s.busy(),"never applied: reported after the retries run out");
        f=go(false);f.s.onNotify(Session.SERVICE,Session.MODE,new byte[]{0});ck(f.changed==0,"mode changed on the earbuds is reported");
        f=go(false);f.s.onNotify(Session.PARTS[2],Session.BATTERY,new byte[]{(byte)57});ck(f.seen[2]==57,"battery: notification updates the case level");
        System.out.println(f.prob);
    }
}
