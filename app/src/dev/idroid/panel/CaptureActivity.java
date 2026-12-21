// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.graphics.ImageFormat;
import android.os.Bundle;
import android.util.Size;
import android.view.*;
import android.widget.*;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** User-operated Camera2 preview. Only a confirmed JPEG leaves the app's cache. */
public final class CaptureActivity extends Activity implements TextureView.SurfaceTextureListener {
    private TextureView preview;
    private ImageView review;
    private TextView status;
    private Button shutter, flip;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader photos;
    private Surface surface;
    private Size stream;
    private File output;
    private int facing = CameraCharacteristics.LENS_FACING_BACK, sensor, generation;
    private boolean active, opening, taking, reviewing, confirmed;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        String id = getIntent().getStringExtra("capture");
        if (id == null || !TabletCamera.validId(id)) { finish(); return; }
        output = TabletCamera.cache(this, id);
        reviewing = state != null && state.getBoolean("review") && output.length() > 0;
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(this);
        root.addView(preview);
        review = new ImageView(this);
        review.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(review);
        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setBackgroundColor(0xba101010);
        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setGravity(Gravity.CENTER);
        controls.addView(status);
        LinearLayout buttons = new LinearLayout(this);
        Button cancel = new Button(this); cancel.setText("取消"); cancel.setOnClickListener(v -> finish());
        flip = new Button(this); flip.setText("切换镜头");
        flip.setOnClickListener(v -> {
            if (reviewing) { reviewing = false; output.delete(); review.setImageDrawable(null); refresh(); open(); }
            else { facing = facing == CameraCharacteristics.LENS_FACING_BACK ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK; close(); open(); }
        });
        shutter = new Button(this); shutter.setOnClickListener(v -> {
            if (!reviewing) { capture(); return; }
            if (!TabletCamera.confirm(this, id)) {
                status.setText("无法确认照片，可重试");
                return;
            }
            confirmed = true;
            setResult(RESULT_OK);
            finish();
        });
        buttons.addView(cancel); buttons.addView(flip); buttons.addView(shutter);
        controls.addView(buttons);
        root.addView(controls, new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM));
        setContentView(root);
        refresh();
        if (reviewing) showImage();
        if (!reviewing && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA},1);
    }

    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] grants) {
        super.onRequestPermissionsResult(code,permissions,grants);
        if (code == 1) {
            if (grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) open();
            else status.setText("未获得摄像头权限，可取消返回。");
        }
    }
    @Override protected void onResume() { super.onResume(); active=true; open(); }
    @Override protected void onPause() { active=false; close(); super.onPause(); }
    @Override protected void onSaveInstanceState(Bundle out) { super.onSaveInstanceState(out); out.putBoolean("review",reviewing); }
    @Override protected void onDestroy() { if (isFinishing() && !confirmed && output != null) output.delete(); super.onDestroy(); }
    @Override public void onSurfaceTextureAvailable(SurfaceTexture tex,int w,int h) { open(); }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture tex,int w,int h) { transform(); }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture tex) { close(); return true; }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture tex) { }

    private void refresh() {
        review.setVisibility(reviewing ? View.VISIBLE : View.GONE);
        shutter.setText(reviewing ? "使用照片" : "拍照");
        flip.setText(reviewing ? "重拍" : "切换镜头");
        shutter.setEnabled(reviewing || session != null && !taking);
        flip.setEnabled(reviewing || session != null && !taking);
        status.setText(reviewing ? "确认后保存到 iOS 照片" : "");
    }

    private static Size size(Size[] sizes,int maxPixels) {
        Size best = sizes[0];
        for (Size s : sizes) {
            long pixels = (long)s.getWidth()*s.getHeight(), current=(long)best.getWidth()*best.getHeight();
            if (pixels <= maxPixels && (current > maxPixels || pixels > current) || current > maxPixels && pixels < current) best=s;
        }
        return best;
    }

    private void open() {
        if (!active || reviewing || opening || device != null || !preview.isAvailable() ||
                checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED) return;
        final int attempt=++generation;
        try {
            CameraManager manager=getSystemService(CameraManager.class);
            String selected=null;
            for (String id:manager.getCameraIdList()) {
                Integer direction=manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
                if (direction!=null && direction==facing) { selected=id; break; }
            }
            if (selected==null) { status.setText("找不到这个镜头"); flip.setEnabled(true); return; }
            CameraCharacteristics info=manager.getCameraCharacteristics(selected);
            sensor=info.get(CameraCharacteristics.SENSOR_ORIENTATION);
            StreamConfigurationMap formats=info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            stream=size(formats.getOutputSizes(SurfaceTexture.class),1280*720);
            Size jpeg=size(formats.getOutputSizes(ImageFormat.JPEG),12_000_000);
            photos=ImageReader.newInstance(jpeg.getWidth(),jpeg.getHeight(),ImageFormat.JPEG,2);
            photos.setOnImageAvailableListener(reader -> receive(reader,attempt),null);
            opening=true;
            manager.openCamera(selected,new CameraDevice.StateCallback(){
                @Override public void onOpened(CameraDevice camera) {
                    if (attempt!=generation || !active) { camera.close(); return; }
                    device=camera; opening=false; configure(attempt);
                }
                @Override public void onDisconnected(CameraDevice camera) { camera.close(); if (attempt==generation) fail("摄像头已断开"); }
                @Override public void onError(CameraDevice camera,int error) { camera.close(); if (attempt==generation) fail("摄像头错误 "+error); }
            },null);
        } catch (RuntimeException | CameraAccessException e) { fail("无法启动摄像头"); }
    }

    private void configure(int attempt) {
        try {
            SurfaceTexture tex=preview.getSurfaceTexture();
            if(tex==null) { close(); return; }
            tex.setDefaultBufferSize(stream.getWidth(),stream.getHeight());
            surface=new Surface(tex); transform();
            device.createCaptureSession(Arrays.asList(surface,photos.getSurface()),new CameraCaptureSession.StateCallback(){
                @Override public void onConfigured(CameraCaptureSession s) {
                    if(attempt!=generation) { s.close(); return; }
                    try {
                        session=s;
                        CaptureRequest.Builder builder=device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                        builder.addTarget(surface);
                        session.setRepeatingRequest(builder.build(),null,null);
                        refresh();
                    } catch (CameraAccessException | RuntimeException e) { fail("无法取景"); }
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    s.close();
                    if(attempt==generation) fail("镜头不支持此取景配置");
                }
            },null);
        } catch (CameraAccessException | RuntimeException e) { fail("无法配置摄像头"); }
    }

    private int rotation() {
        int display=getWindowManager().getDefaultDisplay().getRotation()*90;
        return (sensor+(facing==CameraCharacteristics.LENS_FACING_FRONT ? display : -display)+360)%360;
    }

    private void transform() {
        if (stream==null || preview.getWidth()==0 || preview.getHeight()==0) return;
        float w=preview.getWidth(),h=preview.getHeight();
        boolean swap=rotation()%180!=0;
        float bw=swap ? stream.getHeight():stream.getWidth(), bh=swap ? stream.getWidth():stream.getHeight();
        float scale=Math.min(w/bw,h/bh);
        Matrix m=new Matrix();
        m.setRectToRect(new RectF(0,0,w,h),new RectF((w-bw*scale)/2,(h-bh*scale)/2,(w+bw*scale)/2,(h+bh*scale)/2),Matrix.ScaleToFit.FILL);
        preview.setTransform(m);
    }

    private void capture() {
        if (session==null || taking) return;
        try {
            taking=true; refresh();
            CaptureRequest.Builder b=device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(photos.getSurface());
            b.set(CaptureRequest.JPEG_ORIENTATION,rotation());
            final int attempt=generation;
            session.capture(b.build(),new CameraCaptureSession.CaptureCallback(){
                @Override public void onCaptureFailed(CameraCaptureSession s,CaptureRequest r,CaptureFailure f) {
                    if(attempt==generation) { taking=false; refresh(); status.setText("拍摄失败，可重试"); }
                }
            },null);
        } catch (CameraAccessException | RuntimeException e) { taking=false; refresh(); status.setText("拍摄失败，可重试"); }
    }

    private void receive(ImageReader reader,int attempt) {
        if (attempt!=generation) return;
        try (Image image=reader.acquireNextImage()) {
            if (image==null) return;
            ByteBuffer bytes=image.getPlanes()[0].getBuffer();
            try (FileOutputStream out=new FileOutputStream(output)) {
                while(bytes.hasRemaining()) out.getChannel().write(bytes);
            }
        } catch (Exception e) { taking=false; refresh(); status.setText("无法保存照片"); return; }
        reviewing=true; close(); refresh(); showImage();
    }

    private void showImage() {
        BitmapFactory.Options o=new BitmapFactory.Options(); o.inSampleSize=4;
        android.graphics.Bitmap bitmap=BitmapFactory.decodeFile(output.getPath(),o);
        try {
            android.media.ExifInterface exif=new android.media.ExifInterface(output.getPath());
            int value=exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,1);
            int degrees=value==6?90:value==3?180:value==8?270:0;
            if(bitmap!=null && degrees!=0) { Matrix m=new Matrix();m.postRotate(degrees); bitmap=android.graphics.Bitmap.createBitmap(bitmap,0,0,bitmap.getWidth(),bitmap.getHeight(),m,true); }
        } catch (java.io.IOException ignored) { }
        review.setImageBitmap(bitmap);
    }

    private void fail(String message) { close(); refresh(); status.setText(message); flip.setEnabled(true); }
    private void close() {
        generation++; opening=false; taking=false;
        if(session!=null) { session.close(); session=null; }
        if(device!=null) { device.close(); device=null; }
        if(photos!=null) { photos.close(); photos=null; }
        if(surface!=null) { surface.release(); surface=null; }
    }
}
