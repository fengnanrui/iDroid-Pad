# SPDX-License-Identifier: GPL-3.0-or-later
"""Run production Java completion/release methods with host-only Android stand-ins."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from test_panel_fallback_publication import block

ROOT = Path(__file__).resolve().parents[2]
TOUCH = r'''
public class TouchRelease {
 static class PanelLink {static final int UP=2,CANCEL=3;}
 static class MotionEvent {
  static final int ACTION_UP=1,ACTION_POINTER_UP=6,FLAG_CANCELED=32;
  int action,flags,id;float x,y;
  MotionEvent(int a,int flags,int id,float x,float y){action=a;this.flags=flags;this.id=id;this.x=x;this.y=y;}
  int getActionIndex(){return 0;} int getPointerId(int i){return id;}
  int getFlags(){return flags;} float getX(int i){return x;} float getY(int i){return y;}
 }
 int[] pointerOfFinger={7,8}; float homeStartX=200,homeStartY=200,density=1;
 static final int HOME_TRAVEL_DP=48;
 boolean rightSwipe,homeSwipe;int phase=-1,home,ended=-1;
 int fingerOf(int id,boolean allocate){for(int i=0;i<2;i++)if(pointerOfFinger[i]==id)return i;return -1;}
 long timeOf(MotionEvent e){return 1;}
 void send(long at,int f,int phase,float x,float y){this.phase=phase;ended=f;}
 void sendHome(){home++;}
 void release(MotionEvent e){int action=e.action;switch(action){case MotionEvent.ACTION_UP:
 __UP__
 }}
 static void check(boolean ok,String why){if(!ok)throw new AssertionError(why);}
 public static void main(String[] args){
  for(boolean bottom:new boolean[]{false,true})for(boolean cancel:new boolean[]{false,true}){
   TouchRelease p=new TouchRelease();p.rightSwipe=!bottom;p.homeSwipe=bottom;
   p.release(new MotionEvent(MotionEvent.ACTION_UP,cancel?MotionEvent.FLAG_CANCELED:0,7,bottom?200:100,bottom?100:200));
   check(p.phase==PanelLink.CANCEL,"home/rejection must cancel guest drag");
   check(p.home==(cancel?0:1),"rejected touch synthesized Home");
   check(p.pointerOfFinger[0]==-1&&p.pointerOfFinger[1]==8,"unrelated finger cleared");
  }
  for(boolean cancel:new boolean[]{false,true}){
   TouchRelease p=new TouchRelease();p.rightSwipe=true;
   p.release(new MotionEvent(MotionEvent.ACTION_POINTER_UP,cancel?MotionEvent.FLAG_CANCELED:0,8,100,200));
   check(p.phase==(cancel?PanelLink.CANCEL:PanelLink.UP),"pointer rejection committed UP");
   check(p.home==0&&p.ended==1&&p.pointerOfFinger[0]==7,"multi-touch release corrupted");
  }
  TouchRelease p=new TouchRelease();p.release(new MotionEvent(MotionEvent.ACTION_UP,0,7,201,200));
  check(p.phase==PanelLink.UP&&p.home==0,"ordinary tap broken");
  System.out.println("pointer cancellation, unaffected fingers and Home routing: OK");
 }
}
'''
BOOT = r'''
public class MainActivity {
 final java.lang.ref.WeakReference<MainActivity> self=new java.lang.ref.WeakReference<>(this);
 static class PanelLink {boolean stopped;boolean stopped(){return stopped;}}
 static class HomeReady {int starts;void start(){starts++;}}
 static class Panel {int changes;void clearFailure(){changes++;}void setStatus(String a,String b){changes++;}void showFailure(String a,String b){changes++;}}
 static class Kernel {
  enum State {RUNNING,FAILED} static volatile int generation=1;static volatile boolean ended;
  static boolean started(){return true;}static int generation(){return generation;}static boolean ended(){return ended;}
  static String why(android.content.Context app){return "failed";}static void report(int boot,Runnable r){if(boot==generation)r.run();}
 }
 static class Device {static Device current(android.content.Context app){return new Device();}String words(String s){return s;}}
 static class R {static class string {static final int status_failed=1,status_failed_detail=2,status_first_boot=3,status_first_boot_detail=4;}}
 final PanelLink link=new PanelLink();final HomeReady homeReady=new HomeReady();final Panel panel=new Panel();
 boolean destroyed;Thread bootWatch;int bootWatched=-1;boolean isDestroyed(){return destroyed;}
 __COMPLETE__
 __OBSERVER__
 __WATCH__
 static void check(boolean ok,String why){if(!ok)throw new AssertionError(why);}
 public static void main(String[] args)throws Exception {
  android.content.Context app=new android.content.Context();MainActivity a=new MainActivity();
  a.bootComplete(new PanelLink(),app,false,Kernel.State.RUNNING);
  a.link.stopped=true;a.startHomeReady(a.link);a.bootComplete(a.link,app,false,Kernel.State.FAILED);
  a.link.stopped=false;a.destroyed=true;a.bootComplete(a.link,app,true,Kernel.State.RUNNING);
  check(a.homeReady.starts==0&&a.panel.changes==0&&a.bootWatch==null,"retired boot updated UI");
  a.destroyed=false;a.startHomeReady(a.link);a.bootComplete(a.link,app,true,Kernel.State.RUNNING);
  check(a.homeReady.starts==1&&a.panel.changes==2&&a.bootWatch!=null,"active boot not observed");
  // Explicitly clearing the Activity owner must terminate a still-running boot watcher.
  a.self.clear();android.os.SystemClock.resume.countDown();a.bootWatch.join(1000);
  check(!a.bootWatch.isAlive(),"destroyed activity still watched");
  MainActivity b=new MainActivity();Kernel.ended=true;b.watchBoot(app);b.bootWatch.join(1000);
  check(b.panel.changes==1,"current boot failure not reported");
  MainActivity c=new MainActivity();c.self.clear();c.watchBoot(app);c.bootWatch.join(1000);
  check(c.panel.changes==0,"destroyed activity received failure");
  System.out.println("late boot completion and destroyed Activity watcher: OK");
 }
}
'''

class LifecycleInputTest(unittest.TestCase):
    def compile_run(self, name, source, extras=None):
        with tempfile.TemporaryDirectory() as d:
            paths=[]
            for file, contents in {name+'.java':source, **(extras or {})}.items():
                p=Path(d)/file;p.parent.mkdir(parents=True,exist_ok=True);p.write_text(contents);paths.append(str(p))
            subprocess.run(['javac','--release','8','-d',d,*paths],check=True,timeout=30)
            subprocess.run(['java','-cp',d,name],check=True,timeout=10)

    def test_touch_release(self):
        source=Path(os.environ.get('PAD_PANEL_SOURCE',ROOT/'app/src/dev/idroid/panel/PanelView.java')).read_text()
        self.compile_run('TouchRelease',TOUCH.replace('__UP__',block(source,'case MotionEvent.ACTION_POINTER_UP:')))

    def test_boot_lifecycle(self):
        source=(ROOT/'app/src/dev/idroid/panel/MainActivity.java').read_text()
        self.compile_run('MainActivity',BOOT.replace('__COMPLETE__',block(source,'private void bootComplete(')).replace('__WATCH__',block(source,'private void watchBoot(')).replace('__OBSERVER__',block(source,'private void startHomeReady(')),{
          'android/content/Context.java':'package android.content;public class Context{public String getString(int id){return "status";}}',
          'android/os/SystemClock.java':'''package android.os;public class SystemClock {
           public static final java.util.concurrent.CountDownLatch resume=new java.util.concurrent.CountDownLatch(1);
           public static void sleep(long ms){try{if(!resume.await(2,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("watcher deadline");}catch(InterruptedException e){throw new AssertionError(e);}}
          }'''
        })

if __name__=='__main__':unittest.main()
