// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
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
import java.io.IOException;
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
    private CapturePhoto<Bitmap> photo;
    private CapturePhoto.State photoState = CapturePhoto.State.LOADING;
    private boolean destroyed, permissionAsked;
    private int facing = CameraCharacteristics.LENS_FACING_BACK, sensor, generation;
    private boolean active, opening, taking, reviewing;

    @SuppressWarnings("unchecked")
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        String id = getIntent().getStringExtra("capture");
        if (id == null || !TabletCamera.validId(id)) { finish(); return; }
        Object retained = getLastNonConfigurationInstance();
        photo = retained instanceof CapturePhoto ? (CapturePhoto<Bitmap>) retained : createPhoto(getApplicationContext(), id);
        if (retained == null) {
            String saved = state == null ? null : state.getString("photo");
            if (saved == null && state != null && state.getBoolean("review"))
                saved = TabletCamera.cache(this, id).getName(); // pre-0.6.168 review state
            photo.restore(saved);
        }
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
        Button cancel = new Button(this); cancel.setText("取消"); cancel.setOnClickListener(v -> { if (!confirming()) finish(); });
        flip = new Button(this); flip.setText("切换镜头");
        flip.setOnClickListener(v -> {
            if (reviewing) { photo.retake(); }
            else { facing = facing == CameraCharacteristics.LENS_FACING_BACK ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK; close(); open(); }
        });
        shutter = new Button(this); shutter.setOnClickListener(v -> {
            if (!reviewing) { capture(); return; }
            photo.confirm();
        });
        buttons.addView(cancel); buttons.addView(flip); buttons.addView(shutter);
        controls.addView(buttons);
        root.addView(controls, new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM));
        setContentView(root);
        renderPhoto(photo.snapshot());
        photo.attach(this::renderPhoto);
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
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (photo == null) return;
        CapturePhoto.Snapshot<Bitmap> snapshot = photo.snapshot();
        if (snapshot.file != null) out.putString("photo", snapshot.file.getName());
    }
    @Override public Object onRetainNonConfigurationInstance() { return photo; }
    @Override public void onBackPressed() { if (!confirming()) super.onBackPressed(); }
    private boolean confirming() { return photo != null && photo.snapshot().state == CapturePhoto.State.CONFIRMING; }
    @Override protected void onDestroy() {
        destroyed = true;
        close();
        if (photo != null) {
            photo.attach(null);
            if (!isChangingConfigurations()) photo.close();
        }
        super.onDestroy();
    }
    @Override public void onSurfaceTextureAvailable(SurfaceTexture tex,int w,int h) { open(); }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture tex,int w,int h) { transform(); }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture tex) { close(); return true; }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture tex) { }

    private void renderPhoto(CapturePhoto.Snapshot<Bitmap> snapshot) {
        if (destroyed || isFinishing()) return;
        photoState = snapshot.state;
        reviewing = photoState != CapturePhoto.State.EMPTY;
        if (reviewing) close();
        review.setImageBitmap(snapshot.preview);
        refresh();
        if (photoState == CapturePhoto.State.CONFIRMED) {
            setResult(RESULT_OK);
            finish();
        } else if (snapshot.error) {
            status.setText(photoState == CapturePhoto.State.READY ? "无法确认照片，可重试" : "无法处理照片，请重拍");
        } else if (!reviewing) {
            if (!permissionAsked && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                permissionAsked = true;
                requestPermissions(new String[]{Manifest.permission.CAMERA},1);
            } else open();
        }
    }

    private void refresh() {
        boolean ready = photoState == CapturePhoto.State.READY;
        review.setVisibility(reviewing ? View.VISIBLE : View.GONE);
        shutter.setText(reviewing ? "使用照片" : "拍照");
        flip.setText(reviewing ? "重拍" : "切换镜头");
        shutter.setEnabled(ready || !reviewing && session != null && !taking);
        flip.setEnabled(ready || photoState == CapturePhoto.State.ERROR || !reviewing && session != null && !taking);
        switch (photoState) {
            case LOADING: status.setText("正在读取照片…"); break;
            case SAVING: status.setText("正在处理照片…"); break;
            case CONFIRMING: status.setText("正在保存到 iOS 照片…"); break;
            case READY: status.setText("确认后保存到 iOS 照片"); break;
            case ERROR: status.setText("无法处理照片，请重拍"); break;
            default: status.setText(""); break;
        }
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
        if (destroyed || photo == null || preview == null || !active || reviewing || opening || device != null || !preview.isAvailable() ||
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
        if (attempt!=generation || destroyed) return;
        Image image = null;
        try {
            image = reader.acquireNextImage();
            if (image == null) return;
            ByteBuffer bytes = image.getPlanes()[0].getBuffer();
            Image owned = image;
            if (photo.save(bytes, owned::close)) image = null; // worker owns the Image until written
        } catch (RuntimeException e) {
            taking=false; refresh(); status.setText("无法读取拍摄结果");
        } finally {
            if (image != null) image.close();
        }
    }

    private static CapturePhoto<Bitmap> createPhoto(android.content.Context app, String id) {
        android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
        return new CapturePhoto<>(TabletCamera.cache(app, id), new CapturePhoto.Codec<Bitmap>() {
            @Override public Bitmap decode(File file) throws IOException { return decodePreview(file); }
            @Override public void discard(Bitmap unused) { unused.recycle(); }
        }, new CapturePhoto.Owner() {
            @Override public boolean confirmed() {
                android.content.SharedPreferences pending = app.getSharedPreferences("pad-camera", MODE_PRIVATE);
                return id.equals(pending.getString("id", "")) && pending.getBoolean("confirmed", false);
            }
            @Override public boolean confirm() { return TabletCamera.confirm(app, id); }
        }, task -> ui.post(task));
    }

    /** Worker only: preserve the original JPEG; bound the decoded preview to two megapixels. */
    private static Bitmap decodePreview(File file) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), options);
        options.inSampleSize = CapturePhoto.sampleSize(options.outWidth, options.outHeight, 2_000_000);
        options.inJustDecodeBounds = false;
        Bitmap bitmap = BitmapFactory.decodeFile(file.getPath(), options);
        if (bitmap == null) throw new IOException("invalid JPEG");
        try {
            int degrees = 0;
            try {
                android.media.ExifInterface exif = new android.media.ExifInterface(file.getPath());
                int value = exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1);
                degrees = value == 6 ? 90 : value == 3 ? 180 : value == 8 ? 270 : 0;
            } catch (IOException ignored) { }
            if (degrees != 0) {
                Matrix matrix = new Matrix(); matrix.postRotate(degrees);
                Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
                if (rotated != bitmap) { bitmap.recycle(); bitmap = rotated; }
            }
            return bitmap;
        } catch (RuntimeException | OutOfMemoryError e) {
            bitmap.recycle();
            throw e;
        }
    }

    private void fail(String message) { close(); refresh(); status.setText(message); flip.setEnabled(true); }
    private void close() {
        generation++; opening=false; taking=false;
        if(session!=null) { session.close(); session=null; }
        if(device!=null) { device.close(); device=null; }
        if(photos!=null) {
            ImageReader old = photos; photos = null;
            old.setOnImageAvailableListener(null, null);
            photo.releaseAfterWork(old::close);
        }
        if(surface!=null) { surface.release(); surface=null; }
    }
}
