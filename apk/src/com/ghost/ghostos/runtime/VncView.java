package com.ghost.ghostos.runtime;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Minimal native RFB client for the local Debian VNC display (:1). */
public final class VncView extends View {
    private static final int PORT = 5901;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private Socket socket;
    private DataInputStream in;
    private DataOutputStream out;
    private Bitmap framebuffer;
    private volatile boolean closing;
    private volatile String status = "Disconnected";
    private int remoteWidth, remoteHeight;
    private float downX, downY;

    public VncView(Context context) { super(context); setBackgroundColor(Color.BLACK); setFocusable(true); }

    public void connect() {
        disconnect(); closing = false; status = "Connecting to 127.0.0.1:5901…"; invalidate();
        io.execute(() -> { try { connectBlocking(); } catch (Throwable t) { fail(t); } });
    }

    public void disconnect() {
        closing = true;
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
        socket = null; in = null; out = null; synchronized (this) { framebuffer = null; } status = "Disconnected"; invalidate();
    }

    private void connectBlocking() throws IOException {
        setStatus("Opening socket 127.0.0.1:5901…");
        Socket s = new Socket(); s.connect(new InetSocketAddress("127.0.0.1", PORT), 4000); s.setTcpNoDelay(true); s.setSoTimeout(10000);
        DataInputStream din = new DataInputStream(new BufferedInputStream(s.getInputStream()));
        DataOutputStream dout = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
        setStatus("Waiting for VNC protocol version…");
        byte[] version = new byte[12]; din.readFully(version);
        String serverVersion = new String(version, "US-ASCII").trim();
        if (!serverVersion.startsWith("RFB ")) throw new IOException("Invalid VNC protocol banner: " + serverVersion);
        setStatus("VNC " + serverVersion + " received; negotiating version…");
        dout.write(version); dout.flush();
        setStatus("Waiting for VNC security types…");
        int securityCount = din.readUnsignedByte(); boolean none = false;
        for (int i = 0; i < securityCount; i++) if (din.readUnsignedByte() == 1) none = true;
        if (!none) throw new IOException("VNC server requires unsupported authentication");
        setStatus("Selecting VNC security type: None…");
        dout.writeByte(1); dout.flush();
        setStatus("Waiting for VNC security result…");
        if (din.readInt() != 0) throw new IOException("VNC security negotiation failed");
        setStatus("Sending ClientInit…");
        dout.writeByte(1); dout.flush();
        setStatus("Waiting for VNC framebuffer configuration…");
        int width = din.readUnsignedShort(), height = din.readUnsignedShort();
        byte[] pixelFormat = new byte[16]; din.readFully(pixelFormat);
        int nameLength = din.readInt(); if (nameLength < 0 || nameLength > 65536) throw new IOException("Invalid VNC name");
        byte[] name = new byte[nameLength]; din.readFully(name);
        remoteWidth = width; remoteHeight = height;
        if (remoteWidth <= 0 || remoteHeight <= 0 || remoteWidth > 8192 || remoteHeight > 8192) throw new IOException("Invalid framebuffer size");
        setStatus("VNC framebuffer " + width + "×" + height + "; selecting RGB888 raw updates…");
        // SetPixelFormat is exactly: type (1), padding (3), then the 16-byte
        // format. The previous implementation accidentally wrote trueColor as
        // a two-byte short, shifting every following field and causing
        // Xtigervnc to reject the message as an invalid pixel format.
        // 32bpp, depth 24, little-endian, true-colour, RGB888 shifts 16/8/0.
        dout.writeByte(0);                         // message type
        dout.writeByte(0); dout.writeByte(0); dout.writeByte(0); // padding
        dout.writeByte(32); dout.writeByte(24);     // bitsPerPixel, depth
        dout.writeByte(0); dout.writeByte(1);       // bigEndian, trueColor
        dout.writeShort(255); dout.writeShort(255); dout.writeShort(255);
        dout.writeByte(16); dout.writeByte(8); dout.writeByte(0);
        dout.writeByte(0); dout.writeByte(0); dout.writeByte(0); // padding
        dout.flush();
        dout.writeByte(2); dout.writeByte(0); dout.writeShort(1); dout.writeInt(0); dout.flush();
        synchronized (this) { socket=s; in=din; out=dout; framebuffer=Bitmap.createBitmap(remoteWidth, remoteHeight, Bitmap.Config.ARGB_8888); status="Connected; requesting framebuffer…"; }
        post(this::invalidate); requestUpdate(false);
        readMessages();
    }

    private void readMessages() throws IOException {
        while (!closing) {
            try { int type=in.readUnsignedByte(); if (type == 0) readFramebufferUpdate(); else if (type == 2) { in.readUnsignedByte(); setStatus("Connected; VNC bell received"); } else if (type == 3) { int len=in.readInt(); if(len<0||len>16*1024*1024)throw new IOException("Invalid cut text"); byte[] b=new byte[len];in.readFully(b); setStatus("Connected; clipboard update received"); } else throw new IOException("Unsupported VNC message "+type); }
            catch (SocketTimeoutException timeout) { setStatus("Connected; waiting for framebuffer update…"); }
        }
    }

    private void readFramebufferUpdate() throws IOException {
        in.readUnsignedByte(); int count=in.readUnsignedShort();
        for(int n=0;n<count;n++){int x=in.readUnsignedShort(),y=in.readUnsignedShort(),w=in.readUnsignedShort(),h=in.readUnsignedShort(),encoding=in.readInt(); if(encoding!=0)throw new IOException("Unsupported framebuffer encoding "+encoding); if(x+w>remoteWidth||y+h>remoteHeight)throw new IOException("Invalid framebuffer rectangle"); int[] pixels=new int[w*h]; for(int i=0;i<pixels.length;i++){int b=in.readUnsignedByte(),g=in.readUnsignedByte(),r=in.readUnsignedByte(),a=in.readUnsignedByte();pixels[i]=Color.rgb(r,g,b);} synchronized(this){if(framebuffer!=null)framebuffer.setPixels(pixels,0,w,x,y,w,h);}}
        setStatus("Connected; framebuffer updated"); post(this::invalidate); requestUpdate(true);
    }

    private void requestUpdate(boolean incremental) throws IOException { synchronized(this){if(out==null)return;out.writeByte(3);out.writeByte(incremental?1:0);out.writeShort(0);out.writeShort(0);out.writeShort(remoteWidth);out.writeShort(remoteHeight);out.flush();} }
    private void pointer(int x,int y,boolean down) { try { synchronized(this){if(out==null)return;out.writeByte(5);out.writeByte(down?1:0);out.writeShort(Math.max(0,Math.min(remoteWidth-1,x)));out.writeShort(Math.max(0,Math.min(remoteHeight-1,y)));out.flush();} } catch(IOException e){fail(e);} }
    private void setStatus(String value) { status=value; post(this::invalidate); }
    private void fail(Throwable t){ disconnect(); status="VNC error: "+(t.getMessage()==null?t.getClass().getSimpleName():t.getMessage()); post(this::invalidate); }
    @Override protected void onDraw(Canvas c){super.onDraw(c);Bitmap b; synchronized(this){b=framebuffer;} if(b!=null){float scale=Math.min((float)getWidth()/b.getWidth(),(float)getHeight()/b.getHeight());float w=b.getWidth()*scale,h=b.getHeight()*scale;c.drawBitmap(b,null,new android.graphics.RectF((getWidth()-w)/2,(getHeight()-h)/2,(getWidth()+w)/2,(getHeight()+h)/2),paint);} else {paint.setColor(Color.LTGRAY);paint.setTextSize(16);c.drawText(status,24,40,paint);} }
    @Override public boolean onTouchEvent(MotionEvent e){if(e.getActionMasked()==MotionEvent.ACTION_DOWN||e.getActionMasked()==MotionEvent.ACTION_MOVE||e.getActionMasked()==MotionEvent.ACTION_UP){Bitmap b=framebuffer;if(b!=null){float scale=Math.min((float)getWidth()/b.getWidth(),(float)getHeight()/b.getHeight());float ox=(getWidth()-b.getWidth()*scale)/2,oy=(getHeight()-b.getHeight()*scale)/2;pointer((int)((e.getX()-ox)/scale),(int)((e.getY()-oy)/scale),e.getActionMasked()!=MotionEvent.ACTION_UP);}return true;}return true;}
    public void dispose(){disconnect();io.shutdownNow();}
}
