package com.phone.tiktok;

import android.app.UiAutomation;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.graphics.Rect;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.util.Xml;
import org.xmlpull.v1.XmlSerializer;
import java.io.FileOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import android.util.Base64;
import android.view.accessibility.AccessibilityEvent;
import android.view.MotionEvent;
import android.view.InputDevice;
import android.os.SystemClock;
import java.net.URI;
import java.net.HttpURLConnection;
import java.util.regex.Pattern;

/** Short-lived shell UI dump. Reads the live hierarchy without waiting for the video feed to idle. */
public final class UiDump {
    static int count;
    static long touchDown;
    static float seekX,seekY;
    public static void main(String[] args) throws Exception {
        if(args.length==2 && "--profile-html".equals(args[0])) {respondProfile(args[1]);return;}
        if(args.length==2 && "--resolve-link".equals(args[0])) {
            respondLink(new String(Base64.decode(args[1],Base64.DEFAULT),"UTF-8"),10000);
            return;
        }
        boolean streaming = args.length == 1 && args[0].startsWith("--stream:");
        if (!streaming && (args.length != 1 || !args[0].startsWith("/sdcard/phone_tiktok_ui_") || !args[0].endsWith(".xml"))) {
            throw new IllegalArgumentException("Expected a TikTok temporary UI output path");
        }
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        HandlerThread thread = new HandlerThread("tiktok-ui-dump"); thread.start();
        UiAutomation ui = null;
        try {
            Class<?> bridgeType = Class.forName("android.app.IUiAutomationConnection");
            Object bridge = Class.forName("android.app.UiAutomationConnection").getDeclaredConstructor().newInstance();
            ui = UiAutomation.class.getDeclaredConstructor(Looper.class, bridgeType).newInstance(thread.getLooper(), bridge);
            UiAutomation.class.getDeclaredMethod("connect").invoke(ui);
            AccessibilityServiceInfo info = ui.getServiceInfo();
            info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                    | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            // Window-change/focus events also invalidate Android's accessibility caches.
            // Filtering them out can leave getRootInActiveWindow null after an app restart.
            info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK;
            info.notificationTimeout = 100; ui.setServiceInfo(info);
            if (streaming) {
                System.out.println("TIKTOK_UI_READY"); System.out.flush();
                BufferedReader input = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
                String command;
                while ((command = input.readLine()) != null && !"QUIT".equals(command)) {
                    if(command.startsWith("PROFILE_HTML:")) {respondProfile(command.substring(13));continue;}
                    if("GRID_SCROLL_FORWARD".equals(command) || "GRID_SCROLL_BACKWARD".equals(command)) {
                        try {
                            AccessibilityNodeInfo root=ui.getRootInActiveWindow(),grid=null;
                            try {
                                if(root==null || !tiktok(root))throw new IllegalStateException("Not a TikTok profile");
                                Rect box=new Rect();root.getBoundsInScreen(box);grid=findGrid(root,box.width(),box.height());
                                System.out.println("TIKTOK_GRID_SCROLL:"+(grid==null?"unsupported":grid.performAction("GRID_SCROLL_FORWARD".equals(command)?AccessibilityNodeInfo.ACTION_SCROLL_FORWARD:AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)));
                            }finally{if(grid!=null)grid.recycle();if(root!=null)root.recycle();}
                        }catch(Exception error){System.out.println("TIKTOK_UI_ERROR:"+error.getClass().getSimpleName()+":"+error.getMessage());}
                        System.out.flush();continue;
                    }
                    if("SEEK_HOLD".equals(command) || "SEEK_RELEASE".equals(command)) {
                        try {
                            if("SEEK_HOLD".equals(command)) {
                                holdSeek(ui);Thread.sleep(150);
                                System.out.println("TIKTOK_SEEK_HELD:"+Base64.encodeToString(dump(ui),Base64.NO_WRAP));
                            } else {releaseSeek(ui);System.out.println("TIKTOK_SEEK_RELEASED");}
                        }catch(Exception error){releaseSeek(ui);System.out.println("TIKTOK_UI_ERROR:"+error.getClass().getSimpleName()+":"+error.getMessage());}
                        System.out.flush();continue;
                    }
                    if (command.startsWith("RESOLVE_LINK:")) {
                        respondLink(new String(Base64.decode(command.substring(13),Base64.DEFAULT),"UTF-8"),25000);
                        continue;
                    }
                    if (!"SOURCE".equals(command)) continue;
                    try {
                        byte[] xml = dump(ui);
                        System.out.println("TIKTOK_UI_XML:" + Base64.encodeToString(xml, Base64.NO_WRAP));
                    } catch (Exception error) { System.out.println("TIKTOK_UI_ERROR:" + error.getClass().getSimpleName() + ":" + error.getMessage()); }
                    System.out.flush();
                }
            } else {
                try (FileOutputStream output = new FileOutputStream(args[0])) { output.write(dump(ui)); }
            }
        } finally {
            if(ui!=null)try{releaseSeek(ui);}catch(Exception ignored){}
            if (ui != null) try { UiAutomation.class.getDeclaredMethod("disconnect").invoke(ui); } catch (Exception ignored) { }
            thread.quitSafely();
        }
        System.out.println("TIKTOK_UI_DUMP_OK");
        System.exit(0);
    }

    static void holdSeek(UiAutomation ui) throws Exception {
        releaseSeek(ui);
        AccessibilityNodeInfo root=ui.getRootInActiveWindow(),seek=null;
        try {
            if(root==null || !tiktok(root))throw new IllegalStateException("No TikTok video root");
            seek=findSeek(root);
            if(seek==null)throw new IllegalStateException("No visible video SeekBar");
            Rect box=new Rect();seek.getBoundsInScreen(box);
            AccessibilityNodeInfo.RangeInfo range=seek.getRangeInfo();
            float ratio=range!=null && range.getMax()>range.getMin()?(range.getCurrent()-range.getMin())/(range.getMax()-range.getMin()):.5f;
            float start=box.left+Math.max(0,Math.min(1,ratio))*box.width();
            seekY=box.centerY();seekX=box.left+2;touchDown=SystemClock.uptimeMillis();
            inject(ui,MotionEvent.ACTION_DOWN,start,seekY);Thread.sleep(100);
            for(int step=1;step<=40;step++){inject(ui,MotionEvent.ACTION_MOVE,start+(seekX-start)*step/40f,seekY);Thread.sleep(25);}
        }finally{if(seek!=null)seek.recycle();if(root!=null)root.recycle();}
    }
    static AccessibilityNodeInfo findSeek(AccessibilityNodeInfo node) {
        if(node.isVisibleToUser() && value(node.getClassName()).contains("SeekBar"))return AccessibilityNodeInfo.obtain(node);
        for(int i=0;i<node.getChildCount();i++) {
            AccessibilityNodeInfo child=node.getChild(i);
            if(child==null)continue;
            try{AccessibilityNodeInfo found=findSeek(child);if(found!=null)return found;}finally{child.recycle();}
        }
        return null;
    }
    static void releaseSeek(UiAutomation ui) throws Exception {
        if(touchDown!=0)try{inject(ui,MotionEvent.ACTION_UP,seekX,seekY);}finally{touchDown=0;}
    }
    static void inject(UiAutomation ui,int action,float x,float y) {
        MotionEvent event=MotionEvent.obtain(touchDown,SystemClock.uptimeMillis(),action,x,y,0);event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try{if(!ui.injectInputEvent(event,true))throw new IllegalStateException("Seek touch injection failed");}finally{event.recycle();}
    }

    static AccessibilityNodeInfo findGrid(AccessibilityNodeInfo node,int width,int height) {
        for(int i=0;i<node.getChildCount();i++) {
            AccessibilityNodeInfo child=node.getChild(i);if(child==null)continue;
            try{AccessibilityNodeInfo found=findGrid(child,width,height);if(found!=null)return found;}finally{child.recycle();}
        }
        String type=value(node.getClassName());
        return node.isVisibleToUser() && (type.contains("RecyclerView") || type.contains("GridView")) && hasCover(node,width,height)
                ?AccessibilityNodeInfo.obtain(node):null;
    }
    static boolean hasCover(AccessibilityNodeInfo node,int width,int height) {
        Rect box=new Rect();node.getBoundsInScreen(box);
        if(node.isVisibleToUser() && value(node.getViewIdResourceName()).matches(".*:id/(?:cover|video_cover|post_cover)$"))return true;
        if(node.isVisibleToUser() && value(node.getClassName()).contains("ImageView") && box.width()>=width/5
                && box.width()<=width/2 && box.height()>=box.width() && box.height()<=box.width()*2 && box.top>height/4)return true;
        for(int i=0;i<node.getChildCount();i++) {
            AccessibilityNodeInfo child=node.getChild(i);if(child==null)continue;
            try{if(hasCover(child,width,height))return true;}finally{child.recycle();}
        }
        return false;
    }
    static void respondProfile(String username) throws Exception {
        try{System.out.println("TIKTOK_PROFILE_HTML:"+Base64.encodeToString(profileHtml(username).getBytes("UTF-8"),Base64.NO_WRAP));}
        catch(Exception error){System.out.println("TIKTOK_PROFILE_ERROR:"+Base64.encodeToString((error.getClass().getSimpleName()+": "+error.getMessage()).getBytes("UTF-8"),Base64.NO_WRAP));}
        System.out.flush();
    }
    static String profileHtml(String username) throws Exception {
        if(!username.matches("[A-Za-z0-9_.]{1,24}"))throw new IllegalArgumentException("Invalid TikTok username");
        URI uri=URI.create("https://www.tiktok.com/@"+username);
        long deadline=System.nanoTime()+20000000000L;
        for(int hop=0;hop<5;hop++) {
            String host=uri.getHost();
            if(host==null || !(host.equals("tiktok.com") || host.endsWith(".tiktok.com")) || !"https".equals(uri.getScheme()) || uri.getUserInfo()!=null || uri.getPort()!=-1 && uri.getPort()!=443)
                throw new IllegalArgumentException("Profile redirect is not TikTok HTTPS");
            int remaining=(int)((deadline-System.nanoTime())/1000000L);
            if(remaining<=0)throw new java.net.SocketTimeoutException("Profile request timed out");
            HttpURLConnection connection=(HttpURLConnection)uri.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);connection.setConnectTimeout(Math.min(6000,remaining));connection.setReadTimeout(Math.min(6000,remaining));
            connection.setRequestProperty("User-Agent","Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
            connection.setRequestProperty("Accept","text/html");connection.setRequestProperty("Accept-Language","en-US,en;q=0.9");connection.setRequestProperty("Accept-Encoding","identity");
            try {
                int status=connection.getResponseCode();String location=connection.getHeaderField("Location");
                if(status>=300 && status<400 && location!=null){uri=uri.resolve(location);continue;}
                if(status!=200)throw new java.io.IOException("Profile HTTP "+status);
                try(java.io.InputStream input=connection.getInputStream();ByteArrayOutputStream body=new ByteArrayOutputStream()) {
                    byte[] buffer=new byte[8192];int length;
                    while((length=input.read(buffer))!=-1) {
                        if(System.nanoTime()>deadline)throw new java.net.SocketTimeoutException("Profile body timed out");
                        if(body.size()+length>4*1024*1024)throw new java.io.IOException("Profile HTML exceeds 4 MiB");
                        body.write(buffer,0,length);
                    }
                    return body.toString("UTF-8");
                }
            }finally{connection.disconnect();}
        }
        throw new IllegalStateException("Too many profile redirects");
    }

    /** Use the emulator's network, so the collecting server only needs ADB connectivity. */
    static void respondLink(String link,int timeoutMillis) throws Exception {
        try {
            String resolved=resolveLink(link,timeoutMillis);
            System.out.println("TIKTOK_LINK:"+Base64.encodeToString(resolved.getBytes("UTF-8"),Base64.NO_WRAP));
        } catch(Exception error) {
            String detail=error.getClass().getSimpleName()+": "+error.getMessage();
            System.out.println("TIKTOK_LINK_ERROR:"+Base64.encodeToString(detail.getBytes("UTF-8"),Base64.NO_WRAP));
        }
        System.out.flush();
    }
    static String resolveLink(String text,int timeoutMillis) throws Exception {
        java.util.regex.Matcher match=Pattern.compile("https://[^\\s]+",Pattern.CASE_INSENSITIVE).matcher(text);
        if(!match.find())throw new IllegalArgumentException("No HTTPS TikTok link");
        URI uri=URI.create(match.group());
        long deadline=System.nanoTime()+timeoutMillis*1000000L;
        for(int hop=0;hop<6;hop++) {
            String host=uri.getHost();
            if(host==null || !(host.equals("tiktok.com") || host.endsWith(".tiktok.com")) || !"https".equals(uri.getScheme()) || uri.getUserInfo()!=null)
                throw new IllegalArgumentException("Redirect is not TikTok HTTPS");
            if(Pattern.compile("/(?:video|photo)/[0-9]{10,30}(?:[/?#]|$)").matcher(uri.toString()).find())return uri.toString();
            int remaining=(int)((deadline-System.nanoTime())/1000000L);
            if(remaining<=0)throw new java.net.SocketTimeoutException("Device share-link resolution timed out");
            HttpURLConnection connection=(HttpURLConnection)uri.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            int timeout=Math.max(1,Math.min(8000,remaining/2));
            connection.setConnectTimeout(timeout);connection.setReadTimeout(timeout);
            try {
                int status=connection.getResponseCode();String location=connection.getHeaderField("Location");
                if(!(status==301 || status==302 || status==303 || status==307 || status==308) || location==null)return uri.toString();
                uri=uri.resolve(location);
            } finally {connection.disconnect();}
        }
        throw new IllegalStateException("Too many TikTok share-link redirects");
    }
    static byte[] dump(UiAutomation ui) throws Exception {
            count = 0;
            // Discard cached nodes between commands; a commenter profile and the comment sheet use the same window.
            Class<?> client = Class.forName("android.view.accessibility.AccessibilityInteractionClient");
            client.getDeclaredMethod("clearCache").invoke(client.getDeclaredMethod("getInstance").invoke(null));
            AccessibilityNodeInfo root = null;
            for (int retry = 0; retry < 10 && root == null; retry++) {
                root = ui.getRootInActiveWindow();
                if (root != null && tiktok(root)) break;
                for (AccessibilityWindowInfo window : ui.getWindows()) {
                    if (!window.isActive() && !window.isFocused()) continue;
                    AccessibilityNodeInfo candidate = window.getRoot();
                    if (candidate != null && tiktok(candidate)) {
                        if (root != null) root.recycle(); root = candidate; break;
                    }
                    if (candidate != null) candidate.recycle();
                }
                if (root == null) Thread.sleep(100);
            }
            if (root == null) throw new IllegalStateException("No active accessibility root");
            try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                XmlSerializer xml = Xml.newSerializer(); xml.setOutput(output, "UTF-8");
                xml.startDocument("UTF-8", true); xml.startTag("", "hierarchy");
                xml.attribute("", "rotation", "0"); node(xml, root, 0, 0); xml.endTag("", "hierarchy"); xml.endDocument();
                return output.toByteArray();
            } finally { root.recycle(); }
    }
    static void node(XmlSerializer xml, AccessibilityNodeInfo n, int index, int depth) throws Exception {
        if (++count > 5000 || depth > 75) throw new IllegalStateException("UI hierarchy limit exceeded");
        Rect bounds = new Rect(); n.getBoundsInScreen(bounds);
        xml.startTag("", "node");
        attr(xml,"index",index); attr(xml,"text",value(n.getText())); attr(xml,"resource-id",value(n.getViewIdResourceName()));
        attr(xml,"class",value(n.getClassName())); attr(xml,"package",value(n.getPackageName()));
        attr(xml,"content-desc",value(n.getContentDescription())); attr(xml,"clickable",n.isClickable());
        attr(xml,"long-clickable",n.isLongClickable()); attr(xml,"enabled",n.isEnabled()); attr(xml,"focused",n.isFocused());
        attr(xml,"focusable",n.isFocusable()); attr(xml,"selected",n.isSelected()); attr(xml,"scrollable",n.isScrollable());
        attr(xml,"can-scroll-forward",(n.getActions() & AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)!=0);
        attr(xml,"can-scroll-backward",(n.getActions() & AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)!=0);
        attr(xml,"checkable",n.isCheckable()); attr(xml,"checked",n.isChecked()); attr(xml,"visible-to-user",n.isVisibleToUser());
        attr(xml,"bounds","["+bounds.left+","+bounds.top+"]["+bounds.right+","+bounds.bottom+"]");
        AccessibilityNodeInfo.RangeInfo range=n.getRangeInfo();
        if(range!=null){attr(xml,"range-min",range.getMin());attr(xml,"range-max",range.getMax());attr(xml,"range-current",range.getCurrent());attr(xml,"range-type",range.getType());}
        AccessibilityNodeInfo.CollectionInfo collection=n.getCollectionInfo();
        if(collection!=null){attr(xml,"collection-rows",collection.getRowCount());attr(xml,"collection-columns",collection.getColumnCount());}
        AccessibilityNodeInfo.CollectionItemInfo item=n.getCollectionItemInfo();
        if(item!=null){attr(xml,"item-row",item.getRowIndex());attr(xml,"item-column",item.getColumnIndex());attr(xml,"item-row-span",item.getRowSpan());attr(xml,"item-column-span",item.getColumnSpan());}
        for (int i=0;i<n.getChildCount();i++) {
            AccessibilityNodeInfo child=n.getChild(i);
            if(child!=null) try { if(child.isVisibleToUser()) node(xml,child,i,depth+1); } finally { child.recycle(); }
        }
        xml.endTag("", "node");
    }
    static void attr(XmlSerializer xml,String key,Object value) throws Exception { xml.attribute("",key,String.valueOf(value)); }
    static boolean tiktok(AccessibilityNodeInfo node) {
        String name = value(node.getPackageName());
        return "com.zhiliaoapp.musically".equals(name) || "com.ss.android.ugc.trill".equals(name);
    }
    static String value(CharSequence value) { return value==null?"":value.toString().replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", " "); }
}
