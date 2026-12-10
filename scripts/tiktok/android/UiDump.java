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

/** Short-lived shell UI dump. Reads the live hierarchy without waiting for the video feed to idle. */
public final class UiDump {
    static int count;
    public static void main(String[] args) throws Exception {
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
            if (ui != null) try { UiAutomation.class.getDeclaredMethod("disconnect").invoke(ui); } catch (Exception ignored) { }
            thread.quitSafely();
        }
        System.out.println("TIKTOK_UI_DUMP_OK");
        System.exit(0);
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
