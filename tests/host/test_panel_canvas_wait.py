# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the production draw method with a stalled SurfaceHolder, without Android."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from test_panel_fallback_publication import block

ROOT = Path(__file__).resolve().parents[2]
JAVA = r'''
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
public class CanvasWait {
 final Object lock=new Object(), drawLock=new Object(), pose=new Object(), outline=new Object();
 final Object bitmapBounds=new Object(), bitmapPaint=new Object();
 final Box screen=new Box();
 final CountDownLatch blocked=new CountDownLatch(1), release=new CountDownLatch(1);
 final Holder holder=new Holder();
 boolean acquire, surfaceReady=true, watch, posed, away, failed, panelOn=true;
 int layoutWidth=1,layoutHeight=1,postedWidth,postedHeight,panelRotation;
 long splashStart;
 Object frame=new Object();
 static class Box {float centerX(){return 0;} float centerY(){return 0;}}
 static class Color {static final int BLACK=0;}
 static class SystemClock {static long uptimeMillis(){return 1;}}
 static class PanelGeometry {static float surfaceScale(int a,int b){return 1;}}
 static class DisplayLink {
  static boolean onScreen(CanvasWait p){return false;}
  static void alpha(CanvasWait p,float a){}
 }
 static class Canvas {
  int getWidth(){return 1;} int getHeight(){return 1;}
  void drawColor(int c){} void save(){} void restore(){}
  void scale(float x,float y){} void concat(Object x){}
  void clipRect(int a,int b,int c,int d){} void clipRect(Object r){} void clipPath(Object p){}
  void translate(float x,float y){} void rotate(float a){}
  void drawBitmap(Object b,Object src,Object dst,Object paint){}
 }
 class Holder {
  Canvas lockHardwareCanvas(){if(acquire) stall();return new Canvas();}
  void unlockCanvasAndPost(Canvas c){if(!acquire) stall();}
  void stall(){blocked.countDown();await(release);}
 }
 Holder getHolder(){return holder;}
 void layoutByFrameSize(){} boolean canPose(){return false;}
 float shown(long t){return 1;} float iosShown(long t){return 1;}
 float splashTime(long t){return 0;}
 void drawFailure(Canvas c){} void drawSplash(Canvas c,float t,float a){}
 void refreshGestureExclusion(){}
 __DRAW__
 static void await(CountDownLatch latch) {
  try {if(!latch.await(3,TimeUnit.SECONDS))throw new AssertionError("fixture deadline");}
  catch(InterruptedException e){throw new AssertionError(e);}
 }
 public static void main(String[] args)throws Exception {
  for(boolean acquire:new boolean[]{true,false}) {
   CanvasWait p=new CanvasWait();p.acquire=acquire;
   AtomicReference<Throwable> error=new AtomicReference<>();
   Thread render=new Thread(()->{try{p.draw();}catch(Throwable e){error.set(e);}});
   render.start();await(p.blocked);
   CountDownLatch input=new CountDownLatch(1);
   Thread touch=new Thread(()->{synchronized(p.lock){input.countDown();}});touch.start();
   boolean responsive;
   try {responsive=input.await(500,TimeUnit.MILLISECONDS);}
   finally {p.release.countDown();}
   render.join(3000);touch.join(3000);
   if(error.get()!=null)throw new AssertionError(error.get());
   if(render.isAlive()||touch.isAlive())throw new AssertionError("thread did not finish");
   if(!responsive)throw new AssertionError("touch blocked by canvas "+(acquire?"acquire":"post"));
   if(p.postedWidth!=1||p.postedHeight!=1)throw new AssertionError("surface size not published");
  }
  System.out.println("canvas acquire/post waits leave touch state available: OK");
 }
}
'''


class PanelCanvasWaitTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires JDK")
    def test_real_draw_waits_do_not_block_touch(self):
        source = Path(os.environ.get("PAD_PANEL_SOURCE", ROOT / "app/src/dev/idroid/panel/PanelView.java")).read_text()
        with tempfile.TemporaryDirectory() as d:
            java = Path(d) / "CanvasWait.java"
            java.write_text(JAVA.replace("__DRAW__", block(source, "private void draw()")))
            subprocess.run(["javac", "--release", "8", "-d", d, str(java)], check=True, timeout=30)
            subprocess.run(["java", "-cp", d, "CanvasWait"], check=True, timeout=20)


if __name__ == "__main__":
    unittest.main()
