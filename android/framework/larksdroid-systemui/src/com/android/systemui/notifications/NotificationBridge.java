/* Copyright 2026 Droidloom. SPDX-License-Identifier: GPL-3.0-or-later */
package com.android.systemui.notifications;

import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.AlarmManager;
import android.app.INotificationManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.UriGrantsManager;
import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ImageDecoder;
import android.graphics.drawable.Drawable;
import android.content.pm.ResolveInfo;
import android.media.MediaMetadata;
import android.media.browse.MediaBrowser;
import android.service.media.MediaBrowserService;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import com.android.larksdroid.runtime.HostChannel;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.ServiceManager;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import android.util.LruCache;
import java.io.DataInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Event-driven listener; PendingIntents stay inside Android and never cross the socket. */
public final class NotificationBridge extends NotificationListenerService implements AutoCloseable {
    private static final String TAG = "LarksDroidNotifications";
    private static final int MAX_ACTIVE = 256;
    // Room for a 96 px large icon in hex next to the longest texts.
    private static final int MAX_FRAME = 1<<20;
    /** The artwork's largest side, and its JPEG's size (the host's limit is the same in hex). */
    private static final int ART_SIZE = 640, ART_BYTES = 150_000;
    /** An app that does not answer for its artwork holds notifications up no longer than this. */
    private static final long ART_TIMEOUT_MS = 1000;
    private final Context context;
    private final Handler main;
    private final Object lock = new Object();
    private final LinkedHashMap<String, Entry> active = new LinkedHashMap<>();
    // Keys whose latest post should alert and has not reached the host yet.
    private final HashSet<String> alerting = new HashSet<>();
    private final LruCache<String, String> icons = new LruCache<>(32);
    private final LruCache<String, String> components = new LruCache<>(32);
    private final String session = UUID.randomUUID().toString();
    /** The media session behind each media notification, as SystemUI's MediaDataManager follows it. */
    private final HashMap<String, Media> media = new HashMap<>();
    private long generation;
    private boolean dirty;
    private volatile boolean stopped, connected, listening;
    private volatile HostChannel socket;
    private static final class Entry {
        final StatusBarNotification sbn;
        final String version;
        final int importance;
        /** The notification's channel as ranked, or null. */
        final NotificationChannel channel;
        Entry(StatusBarNotification sbn, String version, int importance, NotificationChannel channel) {
            this.sbn = sbn; this.version = version; this.importance = importance; this.channel = channel;
        }
    }
    /**
     * A media notification's session: every playback or metadata change reposts the
     * notification, so the host's player follows it.
     */
    private final java.util.concurrent.ExecutorService artLoader=java.util.concurrent.Executors.newSingleThreadExecutor();
    private final class Media extends MediaController.Callback {
        final String key;
        final MediaController controller;
        /** The last artwork sent and its JPEG as hex, so an unchanged picture is not encoded again. */
        Bitmap art; String artHex="";
        /** The last artwork loaded from a link, and the song and links it is for. */
        Bitmap linked; String linkedFor="";
        Media(String key, MediaSession.Token token) {
            this.key=key; controller=new MediaController(context,token);
            controller.registerCallback(this,main);
        }
        @Override public void onPlaybackStateChanged(PlaybackState state) { touch(key); }
        @Override public void onMetadataChanged(MediaMetadata metadata) { touch(key); }
        @Override public void onSessionDestroyed() { touch(key); }
        void close() { try { controller.unregisterCallback(this); } catch(Exception ignored) { } }
    }
    /** A new version of [key] with the same notification (its session changed). */
    private void touch(String key) {
        synchronized(lock) {
            Entry entry=active.get(key); if(entry==null) return;
            active.put(key,new Entry(entry.sbn,session+"-"+(++generation),entry.importance,entry.channel));
            dirty=true; lock.notifyAll();
        }
    }
    private void forget(String key) { Media old=media.remove(key); if(old!=null) old.close(); }
    private void forgetAll() { for(Media m:media.values()) m.close(); media.clear(); }
    /** Follows the session a media notification names (MediaDataManager.onNotificationAdded). */
    private void follow(StatusBarNotification sbn) {
        MediaSession.Token token=sbn.getNotification().extras.getParcelable(Notification.EXTRA_MEDIA_SESSION,MediaSession.Token.class);
        Media current=media.get(sbn.getKey());
        if(token==null) { forget(sbn.getKey()); return; }
        if(current!=null && current.controller.getSessionToken().equals(token)) return;
        forget(sbn.getKey());
        try { media.put(sbn.getKey(),new Media(sbn.getKey(),token)); }
        catch(Exception e) { Log.w(TAG,"Media session unavailable: "+e.getClass().getSimpleName()); }
    }
    private final ActiveApps activeApps;
    /** The active apps changed since they were last sent; under lock. */
    private boolean appsDirty;
    public NotificationBridge(Context context) {
        this.context=context; main=new Handler(context.getMainLooper());
        activeApps=new ActiveApps(context,() -> { synchronized(lock) { appsDirty=true; lock.notifyAll(); } });
    }
    public void start() {
        try {
            registerAsSystemService(context, new ComponentName(context, NotificationBridge.class), UserHandle.USER_SYSTEM);
            activeApps.start();
            // PhoneStatusBarPolicy's alarm icon follows the same broadcast.
            context.registerReceiverAsUser(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent intent) { synchronized(lock) { appsDirty=true; lock.notifyAll(); } }
            }, UserHandle.ALL, new IntentFilter(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED), null, main);
            // NfcTile's state: the adapter turning on or off.
            context.registerReceiverAsUser(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent intent) { synchronized(lock) { appsDirty=true; lock.notifyAll(); } }
            }, UserHandle.ALL, new IntentFilter(android.nfc.NfcAdapter.ACTION_ADAPTER_STATE_CHANGED), null, main);
            Log.i(TAG, "LARKSDROID_NOTIFICATIONS_ABI=5;");
            Thread worker = new Thread(this::connect, "larksdroid-notifications");
            worker.setDaemon(true); worker.start();
        } catch (Exception e) { Log.e(TAG, "Notification listener registration failed: " + e.getClass().getSimpleName()); }
    }
    @Override public void onListenerConnected() {
        synchronized (lock) {
            active.clear(); alerting.clear(); forgetAll(); listening=true;
            StatusBarNotification[] all=getActiveNotifications();
            if (all!=null) for (StatusBarNotification sbn:all) put(sbn, getCurrentRanking(), false);
            dirty=true; lock.notifyAll();
        }
    }
    @Override public void onListenerDisconnected() {
        listening=false;
        disconnect();
    }
    @Override public void onNotificationPosted(StatusBarNotification sbn, RankingMap ranking) {
        boolean fresh;
        synchronized(lock) { fresh=!active.containsKey(sbn.getKey()); put(sbn,ranking,true); fresh&=active.containsKey(sbn.getKey()); dirty=true; lock.notifyAll(); }
        if(fresh) fullScreen(sbn,ranking);
    }
    /**
     * SystemUI's full-screen intent: a ringing alarm or call opens its screen.
     * Android cannot see whether the host is locked or in use, so it always
     * opens; the host shows that window over its lock screen and wakes it.
     */
    private void fullScreen(StatusBarNotification sbn, RankingMap map) {
        Notification n=sbn.getNotification();
        if(n.fullScreenIntent==null) return;
        Ranking rank=new Ranking();
        if(map!=null && map.getRanking(sbn.getKey(),rank) && rank.getImportance()<NotificationManager.IMPORTANCE_HIGH) return;
        try {
            ActivityOptions options=ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
            n.fullScreenIntent.send(context,0,null,null,null,null,options.toBundle());
        } catch(Exception e) { Log.w(TAG,"Full-screen intent unavailable: "+e.getClass().getSimpleName()); }
    }
    /** A channel's importance changed (from the notification settings, say): repost quietly. */
    @Override public void onNotificationRankingUpdate(RankingMap map) {
        synchronized(lock) {
            for(Entry entry:new ArrayList<>(active.values())) {
                Ranking rank=new Ranking();
                if(map!=null && map.getRanking(entry.sbn.getKey(),rank) && rank.getImportance()!=entry.importance) {
                    put(entry.sbn,map,false); dirty=true;
                }
            }
            lock.notifyAll();
        }
    }
    @Override public void onNotificationRemoved(StatusBarNotification sbn) {
        synchronized(lock) { active.remove(sbn.getKey()); alerting.remove(sbn.getKey()); forget(sbn.getKey()); dirty=true; lock.notifyAll(); }
    }
    private void put(StatusBarNotification sbn, RankingMap map, boolean live) {
        Ranking rank = new Ranking();
        boolean ranked = map!=null && map.getRanking(sbn.getKey(),rank);
        int importance=ranked?rank.getImportance():NotificationManager.IMPORTANCE_DEFAULT;
        if (ranked && (rank.isSuspended() || importance==NotificationManager.IMPORTANCE_NONE)) {
            active.remove(sbn.getKey()); alerting.remove(sbn.getKey()); forget(sbn.getKey()); return;
        }
        boolean update=active.containsKey(sbn.getKey());
        if (!update && active.size()>=MAX_ACTIVE) { String oldest=active.keySet().iterator().next(); active.remove(oldest); alerting.remove(oldest); forget(oldest); }
        active.put(sbn.getKey(),new Entry(sbn,session+"-"+(++generation),importance,ranked?rank.getChannel():null));
        follow(sbn);
        if (live && alerts(sbn,rank,ranked,importance,update)) alerting.add(sbn.getKey());
    }
    /** SystemUI's heads-up decision: HIGH importance, and the post says something new. */
    private static boolean alerts(StatusBarNotification sbn, Ranking rank, boolean ranked, int importance, boolean update) {
        Notification n=sbn.getNotification();
        if (importance<NotificationManager.IMPORTANCE_HIGH || n.isGroupSummary() || n.suppressAlertingDueToGrouping()) return false;
        if (update && (n.flags & Notification.FLAG_ONLY_ALERT_ONCE)!=0) return false;
        return !ranked || ((rank.getSuppressedVisualEffects() & NotificationManager.Policy.SUPPRESSED_EFFECT_PEEK)==0 && rank.isTextChanged());
    }
    private void connect() {
        com.android.larksdroid.runtime.CpuPlacement.background();
        while (!stopped) {
            try (HostChannel current = HostChannel.open(HostChannel.NOTIFICATIONS)) {
                socket=current;
                DataOutputStream out=new DataOutputStream(current.getOutputStream());
                send(out,new JSONObject().put("type","hello").put("abi",5));
                current.setSoTimeout(5000);
                DataInputStream input=new DataInputStream(current.getInputStream());
                int helloLength=input.readInt();
                if(helloLength<=0 || helloLength>4096) throw new IllegalArgumentException();
                byte[] helloBytes=new byte[helloLength]; input.readFully(helloBytes);
                JSONObject hello=new JSONObject(new String(helloBytes,StandardCharsets.UTF_8));
                if(!"hello".equals(hello.optString("type")) || hello.optInt("abi")!=5) throw new IllegalArgumentException();
                current.setSoTimeout(0);
                connected=true;
                Thread writer=new Thread(() -> writeSnapshots(current,out),"larksdroid-notifications-out");
                writer.setDaemon(true); writer.start();
                synchronized(lock) { dirty=true; appsDirty=true; lock.notifyAll(); }
                try {
                    while(!stopped) {
                        int length=input.readInt();
                        if(length<=0 || length>4096) throw new IllegalArgumentException();
                        byte[] bytes=new byte[length]; input.readFully(bytes);
                        JSONObject message=new JSONObject(new String(bytes,StandardCharsets.UTF_8));
                        main.post(() -> command(message));
                    }
                } finally {
                    connected=false; closeSocket(current);
                    synchronized(lock) { lock.notifyAll(); }
                    writer.join();
                }
            } catch(Exception e) {
                if(!stopped) Log.w(TAG,"Notification transport disconnected: "+e.getClass().getSimpleName());
            } finally { connected=false; socket=null; }
            if(!stopped) try { Thread.sleep(2000); } catch(InterruptedException ignored) { }
        }
    }
    private void writeSnapshots(HostChannel current, DataOutputStream out) {
        com.android.larksdroid.runtime.CpuPlacement.background();
        LinkedHashMap<String,String> sent = new LinkedHashMap<>();
        boolean initial = true;
        try {
            while(!stopped && connected) {
                ArrayList<Entry> entries;
                HashSet<String> alerts;
                boolean apps;
                synchronized(lock) {
                    while(!stopped && connected && !appsDirty && (!dirty || !listening)) lock.wait();
                    if(stopped || !connected) return;
                    apps=appsDirty; appsDirty=false;
                }
                if(apps) {
                    send(out,new JSONObject().put("type","active").put("apps",activeApps.list()));
                    send(out,new JSONObject().put("type","alarm").put("at",nextAlarm()));
                    send(out,new JSONObject().put("type","nfc").put("state",nfcState()));
                }
                synchronized(lock) {
                    if(!dirty || !listening) continue;
                    entries=new ArrayList<>(active.values()); dirty=false;
                    alerts=new HashSet<>(alerting); alerting.clear();
                }
                LinkedHashMap<String,String> next = new LinkedHashMap<>();
                if(initial) send(out,new JSONObject().put("type","begin"));
                else {
                    // Retire entries before adding replacements so a full host set
                    // never transiently exceeds MAX_ACTIVE during a delta update.
                    HashSet<String> present = new HashSet<>();
                    for(Entry entry:entries) present.add(entry.sbn.getKey());
                    for(String key:sent.keySet()) if(!present.contains(key))
                        send(out,new JSONObject().put("type","remove").put("key",key).put("version",sent.get(key)));
                }
                for(Entry entry:entries) {
                    String key=entry.sbn.getKey();
                    if(!initial && entry.version.equals(sent.get(key))) {
                        next.put(key,entry.version); continue;
                    }
                    try {
                        send(out,new JSONObject().put("type","post").put("notification",encode(entry,alerts.contains(key))));
                        next.put(key,entry.version);
                    } catch(org.json.JSONException | android.content.pm.PackageManager.NameNotFoundException e) {
                        // Preserve the acknowledged version so a later event retries this entry.
                        // An app removed during encoding is retired by the following removal event.
                        if(sent.containsKey(key)) next.put(key,sent.get(key));
                    }
                }
                if(initial) send(out,new JSONObject().put("type","end"));
                sent=next; initial=false;
            }
        } catch(Exception e) { closeSocket(current); }
    }
    private JSONObject encode(Entry entry, boolean alert) throws Exception {
        StatusBarNotification sbn=entry.sbn; Notification n=sbn.getNotification(); Bundle extras=n.extras;
        CharSequence convTitle=extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE);
        boolean hasMessages=extras.getParcelableArray(Notification.EXTRA_MESSAGES)!=null;
        String title=text(hasMessages && convTitle!=null && convTitle.length()>0
                ? convTitle : extras.getCharSequence(Notification.EXTRA_TITLE),2048);
        CharSequence big=extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        String body=text(big!=null?big:extras.getCharSequence(Notification.EXTRA_TEXT),8192);
        if(body.isEmpty()) {
            CharSequence[] lines=extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
            if(lines!=null) body=text(android.text.TextUtils.join("\n",lines),8192);
        }
        String component=component(sbn);
        JSONArray actions=new JSONArray();
        // Without a content intent, a tap still opens the app at its launcher activity.
        if(n.contentIntent!=null || !component.isEmpty()) actions.put(new JSONObject().put("key","default").put("label","Open"));
        if(n.actions!=null) for(int i=0;i<Math.min(n.actions.length,16);i++) {
            Notification.Action action=n.actions[i];
            // The standard D-Bus interface has no portable inline-reply field.
            if(action.actionIntent!=null && action.getRemoteInputs()==null)
                actions.put(new JSONObject().put("key","action-"+i).put("label",text(action.title,256))
                        .put("intent",intentName(action.actionIntent)));
        }
        int max=extras.getInt(Notification.EXTRA_PROGRESS_MAX,0), value=extras.getInt(Notification.EXTRA_PROGRESS,0);
        int progress=max>0 && !extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)
                ? (int)Math.max(0,Math.min(100,(long)value*100/max)) : -1;
        android.content.pm.ApplicationInfo info=context.getPackageManager().getApplicationInfo(sbn.getPackageName(),0);
        String label=context.getPackageManager().getApplicationLabel(info).toString();
        NotificationChannel channel=entry.channel;
        Media session; synchronized(lock) { session=media.get(sbn.getKey()); }
        JSONObject player=session==null?null:player(session,sbn,n,extras);
        long[] chrono=chronometer(sbn,n,extras);
        return new JSONObject().put("key",sbn.getKey()).put("version",entry.version).put("package",sbn.getPackageName())
                .put("app",text(label,256)).put("title",title).put("body",body).put("actions",actions)
                // Android HIGH requests a heads-up alert; it does not mean a critical
                // desktop event that must remain visible until explicitly dismissed.
                .put("urgency",entry.importance<=NotificationManager.IMPORTANCE_LOW?0:1)
                .put("ongoing",sbn.isOngoing()).put("clearable",sbn.isClearable())
                .put("alert",alert)
                // Ungrouped notifications get a unique group key; the host groups those by app.
                .put("group",sbn.isGroup()?text(sbn.getGroupKey(),512):"")
                .put("summary",n.isGroupSummary())
                .put("when",n.when!=0?n.when:sbn.getPostTime())
                .put("progress",progress)
                .put("category",n.category==null?"":text(n.category,64))
                // A notification for every user (-1) shows as the current one's.
                .put("user",sbn.getNormalizedUserId()).put("component",component)
                // The host names the app icon through its desktop entry when it has one.
                .put("icon",component.isEmpty()?icon(sbn.getPackageName()):"")
                // A player's artwork travels with the player.
                .put("large_icon",player!=null?"":largeIcon(n))
                // The status bar icon, white on clear; the host tints it.
                .put("small_icon",smallIcon(n))
                // The app's count (EvolutionX's statusbar_notif_count badge).
                .put("number",Math.max(0,n.number))
                // The header's sub text (a download's time left), or empty.
                .put("sub_text",text(extras.getCharSequence(Notification.EXTRA_SUB_TEXT),256))
                // For EvolutionX's Dynamic Bar: the channel id and DeskClock's action intents
                // tell a timer from a stopwatch; the chronometer gives its time; CallStyle a call.
                .put("channel_id",channel==null?"":text(channel.getId(),1024))
                .put("chronometer",chrono[0])
                .put("count_down",chrono[1]!=0)
                .put("call",callType(n,extras))
                // The notification settings: the channel's name, and whether the user may
                // change its importance (SystemUI's NotificationInfo rules).
                .put("channel",channel==null?"":text(channel.getName(),256))
                .put("configurable",configurable(channel,info))
                .put("messages",messages(extras))
                .put("group_conversation",extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION))
                .put("sender_icons",senderIcons(extras))
                .put("media",player==null?JSONObject.NULL:player);
    }
    /**
     * The player SystemUI's media controls show for a session (MediaDataManager,
     * MediaActions): what plays, where it is, and the buttons the app offers.
     */
    private JSONObject player(Media media, StatusBarNotification sbn, Notification n, Bundle extras) throws Exception {
        MediaController controller=media.controller;
        PlaybackState state=controller.getPlaybackState();
        MediaMetadata meta=controller.getMetadata();
        int playback=state==null?PlaybackState.STATE_NONE:state.getState();
        boolean playing=playback==PlaybackState.STATE_PLAYING || playback==PlaybackState.STATE_FAST_FORWARDING
                || playback==PlaybackState.STATE_REWINDING;
        boolean buffering=playback==PlaybackState.STATE_BUFFERING || playback==PlaybackState.STATE_CONNECTING;
        long duration=meta==null?0:Math.max(0,meta.getLong(MediaMetadata.METADATA_KEY_DURATION));
        long position=state==null?0:Math.max(0,state.getPosition());
        float speed=state==null?0:state.getPlaybackSpeed();
        if(playing && state.getLastPositionUpdateTime()>0)
            position+=(long)((SystemClock.elapsedRealtime()-state.getLastPositionUpdateTime())*speed);
        if(duration>0) position=Math.min(position,duration);
        long actions=state==null?0:state.getActions();
        // As MediaDataManager: the session's metadata, else the notification's text.
        String title=first(meta,MediaMetadata.METADATA_KEY_DISPLAY_TITLE,MediaMetadata.METADATA_KEY_TITLE);
        if(title.isEmpty()) title=text(extras.getCharSequence(Notification.EXTRA_TITLE),1024);
        String artist=first(meta,MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,MediaMetadata.METADATA_KEY_ARTIST,MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
        if(artist.isEmpty()) artist=text(extras.getCharSequence(Notification.EXTRA_TEXT),1024);
        JSONArray custom=new JSONArray();
        if(state!=null) for(PlaybackState.CustomAction action:state.getCustomActions()) {
            if(custom.length()>=4) break;
            custom.put(new JSONObject().put("id",text(action.getAction(),256)).put("label",text(action.getName(),256))
                    .put("icon",actionIcon(controller.getPackageName(),action.getIcon())));
        }
        return new JSONObject().put("playing",playing).put("buffering",buffering)
                .put("position",position).put("rate",Math.round((playing?speed:0)*1000)).put("duration",duration)
                .put("title",title).put("artist",artist).put("album",first(meta,MediaMetadata.METADATA_KEY_ALBUM))
                .put("art",art(media,meta,sbn,n))
                // The player draws the small icon at 24 dp: 96 px keeps it sharp.
                .put("icon",smallIcon(n,96))
                .put("play",(actions&(PlaybackState.ACTION_PLAY|PlaybackState.ACTION_PLAY_PAUSE))!=0)
                .put("pause",(actions&(PlaybackState.ACTION_PAUSE|PlaybackState.ACTION_PLAY_PAUSE))!=0)
                .put("next",(actions&PlaybackState.ACTION_SKIP_TO_NEXT)!=0)
                .put("previous",(actions&PlaybackState.ACTION_SKIP_TO_PREVIOUS)!=0)
                .put("seek",duration>0 && (actions&PlaybackState.ACTION_SEEK_TO)!=0)
                .put("custom",custom)
                // SystemUI keeps a resume player for apps with a media browser (MediaDataProcessor.isAbleToResume).
                .put("resumable",resumable(controller.getPackageName()));
    }
    private final HashMap<String,Boolean> browsers=new HashMap<>();
    /** The app's MediaBrowserService, which SystemUI's resume player plays through, or null. */
    private ComponentName browser(String pkg) {
        try {
            java.util.List<ResolveInfo> found=context.getPackageManager().queryIntentServices(
                    new Intent(MediaBrowserService.SERVICE_INTERFACE).setPackage(pkg),0);
            if(found==null || found.isEmpty() || found.get(0).serviceInfo==null) return null;
            return new ComponentName(pkg,found.get(0).serviceInfo.name);
        } catch(Exception e) { return null; }
    }
    private boolean resumable(String pkg) {
        synchronized(browsers) {
            Boolean known=browsers.get(pkg);
            if(known==null) { known=browser(pkg)!=null; browsers.put(pkg,known); }
            return known;
        }
    }
    /** The host's resume player was pressed: as ResumeMediaBrowser.restart, connect to the
     *  app's media browser (asking for its recent media) and play its session. */
    private void resume(String pkg) {
        ComponentName component=browser(pkg);
        if(component==null) return;
        main.post(() -> {
            Bundle hints=new Bundle(); hints.putBoolean(MediaBrowserService.BrowserRoot.EXTRA_RECENT,true);
            final MediaBrowser[] holder=new MediaBrowser[1];
            holder[0]=new MediaBrowser(context,component,new MediaBrowser.ConnectionCallback() {
                @Override public void onConnected() {
                    try {
                        MediaController controller=new MediaController(context,holder[0].getSessionToken());
                        controller.getTransportControls().prepare();
                        controller.getTransportControls().play();
                    } catch(Exception e) { Log.w(TAG,"resume "+pkg+" failed",e); }
                    // Long enough for the app to start its own foreground playback.
                    main.postDelayed(() -> holder[0].disconnect(),10_000);
                }
                @Override public void onConnectionFailed() { Log.w(TAG,"resume "+pkg+": media browser refused"); }
                @Override public void onConnectionSuspended() { }
            },hints);
            holder[0].connect();
        });
    }
    private static String first(MediaMetadata meta,String... keys) {
        if(meta==null) return "";
        for(String key:keys) { String value=text(meta.getText(key),1024); if(!value.isEmpty()) return value; }
        return "";
    }
    /**
     * The album art as a JPEG of at most ART_SIZE px, as hex: from the song's art link (often
     * larger than the session's bitmap, MediaDataLoader), else the session's bitmap, else the
     * notification's large icon.
     */
    private String art(Media media, MediaMetadata meta, StatusBarNotification sbn, Notification n) {
        Bitmap bitmap=meta==null?null:linkedArt(media,meta,sbn);
        if(bitmap==null && meta!=null) bitmap=meta.getBitmap(MediaMetadata.METADATA_KEY_ART);
        if(bitmap==null && meta!=null) bitmap=meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        if(bitmap==null && meta!=null) bitmap=meta.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
        try {
            if(bitmap==null && n.getLargeIcon()!=null) {
                Drawable drawable=n.getLargeIcon().loadDrawable(context);
                if(drawable instanceof android.graphics.drawable.BitmapDrawable b) bitmap=b.getBitmap();
            }
            if(bitmap==null) { media.art=null; media.artHex=""; return ""; }
            if(media.art!=null && (media.art==bitmap || media.art.sameAs(bitmap))) return media.artHex;
            float scale=Math.min(1f,(float)ART_SIZE/Math.max(bitmap.getWidth(),bitmap.getHeight()));
            Bitmap small=Bitmap.createScaledBitmap(bitmap,Math.max(1,Math.round(bitmap.getWidth()*scale)),
                    Math.max(1,Math.round(bitmap.getHeight()*scale)),true);
            String hex="";
            for(int quality:new int[]{90,80,60,40}) {
                ByteArrayOutputStream out=new ByteArrayOutputStream();
                small.compress(Bitmap.CompressFormat.JPEG,quality,out);
                if(out.size()<=ART_BYTES) { hex=hexBytes(out.toByteArray()); break; }
            }
            if(small!=bitmap) small.recycle();
            media.art=bitmap; media.artHex=hex; return hex;
        } catch(Exception e) { return ""; }
    }
    /** The artwork behind the song's content links, or null. Links the app may not read are skipped. */
    private Bitmap linkedArt(Media media, MediaMetadata meta, StatusBarNotification sbn) {
        java.util.ArrayList<Uri> links=new java.util.ArrayList<>();
        StringBuilder song=new StringBuilder();
        for(String key:new String[]{MediaMetadata.METADATA_KEY_TITLE,MediaMetadata.METADATA_KEY_ALBUM})
            song.append(meta.getText(key)).append('\n');
        for(String key:new String[]{MediaMetadata.METADATA_KEY_ALBUM_ART_URI,MediaMetadata.METADATA_KEY_ART_URI,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI}) {
            String value=meta.getString(key);
            if(value==null || value.isEmpty()) continue;
            song.append(value).append('\n');
            Uri link=Uri.parse(value);
            if(ContentResolver.SCHEME_CONTENT.equals(link.getScheme())) links.add(link);
        }
        if(links.isEmpty()) { media.linked=null; media.linkedFor=""; return null; }
        String wanted=song.toString();
        if(media.linkedFor.equals(wanted)) return media.linked;
        media.linked=null; media.linkedFor="";
        java.util.concurrent.Future<Bitmap> load=artLoader.submit(() -> {
            for(Uri link:links) {
                try {
                    UriGrantsManager.getService().checkGrantUriPermission_ignoreNonSystem(sbn.getUid(),
                            sbn.getPackageName(),ContentProvider.getUriWithoutUserId(link),
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                            ContentProvider.getUserIdFromUri(link,sbn.getNormalizedUserId()));
                    return ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.getContentResolver(),link),
                            (decoder,info,source) -> {
                        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                        int width=info.getSize().getWidth(), height=info.getSize().getHeight();
                        float scale=Math.min(1f,(float)ART_SIZE/Math.max(width,height));
                        decoder.setTargetSize(Math.max(1,Math.round(width*scale)),Math.max(1,Math.round(height*scale)));
                    });
                } catch(Exception e) { Log.w(TAG,"Artwork link unavailable: "+e.getClass().getSimpleName()); }
            }
            return null;
        });
        try {
            media.linked=load.get(ART_TIMEOUT_MS,java.util.concurrent.TimeUnit.MILLISECONDS);
            // A picture not there yet is asked for again with the session's next change.
            if(media.linked!=null) media.linkedFor=wanted;
        } catch(java.util.concurrent.TimeoutException e) {
            load.cancel(true); media.linkedFor=wanted;
        } catch(Exception e) { }
        return media.linked;
    }
    /**
     * A custom action's icon as the media player's button shows it: at the
     * drawable's own size (centerInside never enlarges it), as a square of
     * its larger side at 2 px per dp (at most 48 dp, the button), RGBA as
     * hex. Without an intrinsic size it is 24 dp (48 px).
     */
    private String actionIcon(String pkg,int id) {
        try {
            android.content.res.Resources res=context.getPackageManager().getResourcesForApplication(pkg);
            Drawable drawable=res.getDrawable(id,null);
            if(drawable==null) return "";
            float toPixels=2f/res.getDisplayMetrics().density;
            int width=drawable.getIntrinsicWidth(), height=drawable.getIntrinsicHeight();
            int w=width>0?Math.min(96,Math.max(1,Math.round(width*toPixels))):48;
            int h=height>0?Math.min(96,Math.max(1,Math.round(height*toPixels))):48;
            final int size=Math.max(w,h);
            int left=(size-w)/2, top=(size-h)/2;
            Bitmap bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888);
            drawable.setBounds(left,top,left+w,top+h); drawable.draw(new Canvas(bitmap));
            int[] pixels=new int[size*size]; bitmap.getPixels(pixels,0,size,0,0,size,size); bitmap.recycle();
            StringBuilder out=new StringBuilder(size*size*8);
            for(int pixel:pixels) { hex(out,(pixel>>16)&255); hex(out,(pixel>>8)&255); hex(out,pixel&255); hex(out,(pixel>>>24)&255); }
            return out.toString();
        } catch(Exception e) { return ""; }
    }
    private static String hexBytes(byte[] bytes) {
        StringBuilder out=new StringBuilder(bytes.length*2);
        for(byte b:bytes) hex(out,b&255);
        return out.toString();
    }
    /** A media button pressed on the host's player (MediaControlPanel's actions). */
    private void mediaCommand(JSONObject message) throws Exception {
        Media m; synchronized(lock) { m=media.get(message.getString("key")); }
        if(m==null) return;
        MediaController.TransportControls controls=m.controller.getTransportControls();
        switch(message.getString("command")) {
            case "play" -> controls.play();
            case "pause" -> controls.pause();
            case "next" -> controls.skipToNext();
            case "previous" -> controls.skipToPrevious();
            case "seek" -> controls.seekTo(Math.max(0,message.getLong("position")));
            case "custom" -> {
                PlaybackState state=m.controller.getPlaybackState();
                String id=message.getString("action");
                if(state!=null) for(PlaybackState.CustomAction action:state.getCustomActions())
                    if(action.getAction().equals(id)) { controls.sendCustomAction(action,action.getExtras()); break; }
            }
            default -> { }
        }
    }
    /** The launcher activity LarksDroid's desktop entry for this package names, or "". */
    private String component(StatusBarNotification sbn) {
        String cached=components.get(sbn.getPackageName()); if(cached!=null) return cached;
        Intent launch=launchIntent(sbn);
        String component=launch==null || launch.getComponent()==null ? "" : launch.getComponent().flattenToString();
        components.put(sbn.getPackageName(),component); return component;
    }
    private String icon(String pkg) {
        String cached=icons.get(pkg); if(cached!=null) return cached;
        String pixels="";
        try { pixels=pixels(context.getPackageManager().getApplicationIcon(pkg),48); } catch(Exception ignored) { }
        icons.put(pkg,pixels); return pixels;
    }
    /** Larks draws a sender's picture in a 40 dp circle (117 px here) and
     *  the expanded right icon at 48 dp (140 px): 96 px came out soft. */
    private static final int LARGE_ICON=144;
    private String largeIcon(Notification n) {
        if(n.getLargeIcon()==null) return "";
        try { return pixels(n.getLargeIcon().loadDrawable(context),LARGE_ICON); } catch(Exception e) { return ""; }
    }
    private static boolean configurable(NotificationChannel channel, android.content.pm.ApplicationInfo info) {
        return channel!=null && !channel.isImportanceLockedByCriticalDeviceFunction()
                && (channel.isBlockable() || !info.isSystemApp());
    }
    /** The notification settings Larks shows on a long press. */
    private void control(Entry entry, String action) throws Exception {
        StatusBarNotification sbn=entry.sbn; NotificationChannel channel=entry.channel;
        if(action.equals("x-larks-settings")) {
            Intent intent=channel!=null
                    ? new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID,channel.getId())
                    : new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            intent.putExtra(Settings.EXTRA_APP_PACKAGE,sbn.getPackageName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivityAsUser(intent,sbn.getUser());
            return;
        }
        int importance=action.equals("x-larks-alerting")?NotificationManager.IMPORTANCE_DEFAULT
                : action.equals("x-larks-silent")?NotificationManager.IMPORTANCE_LOW
                : action.equals("x-larks-turn-off")?NotificationManager.IMPORTANCE_NONE : -1;
        android.content.pm.ApplicationInfo info=context.getPackageManager().getApplicationInfo(sbn.getPackageName(),0);
        if(importance<0 || !configurable(channel,info)) return;
        // As SystemUI's NotificationInfo applies its choice.
        NotificationChannel update=channel.copy();
        update.setImportance(importance);
        update.lockFields(NotificationChannel.USER_LOCKED_IMPORTANCE);
        INotificationManager.Stub.asInterface(ServiceManager.getService("notification"))
                .updateNotificationChannelForPackage(sbn.getPackageName(),sbn.getUid(),update);
    }
    /** 96 px = 4 px per dp of the 24 dp icon: the status bar draws it at
     *  15 dp (~44 px here), and a 48 px source blurred there. */
    private String smallIcon(Notification n) { return smallIcon(n,96); }
    private String smallIcon(Notification n,int size) {
        if(n.getSmallIcon()==null) return "";
        try { return pixels(n.getSmallIcon().loadDrawable(context),size); } catch(Exception e) { return ""; }
    }
    private static final int SENDER_ICON=120;
    private JSONObject senderIcons(Bundle extras) throws org.json.JSONException {
        JSONObject result=new JSONObject();
        android.os.Parcelable[] raw=extras.getParcelableArray(Notification.EXTRA_MESSAGES);
        if(raw==null) return result;
        java.util.List<Notification.MessagingStyle.Message> all=Notification.MessagingStyle.Message.getMessagesFromBundleArray(raw);
        for(int i=Math.max(0,all.size()-5);i<all.size();i++) {
            Notification.MessagingStyle.Message message=all.get(i);
            android.app.Person person=message.getSenderPerson();
            if(person==null || person.getIcon()==null) continue;
            String name=text(person.getName(),256);
            if(name.isEmpty() || result.has(name)) continue;
            try {
                Drawable d=person.getIcon().loadDrawable(context);
                if(d!=null) result.put(name,pixels(d,SENDER_ICON));
            } catch(Exception ignored) { }
        }
        return result;
    }
    private static JSONArray messages(Bundle extras) throws org.json.JSONException {
        JSONArray messages=new JSONArray();
        android.os.Parcelable[] raw=extras.getParcelableArray(Notification.EXTRA_MESSAGES);
        if(raw==null) return messages;
        java.util.List<Notification.MessagingStyle.Message> all=Notification.MessagingStyle.Message.getMessagesFromBundleArray(raw);
        for(int i=Math.max(0,all.size()-5);i<all.size();i++) {
            Notification.MessagingStyle.Message message=all.get(i);
            CharSequence sender=message.getSenderPerson()!=null?message.getSenderPerson().getName():message.getSender();
            messages.put(new JSONObject().put("sender",text(sender,256)).put("text",text(message.getText(),1024)));
        }
        return messages;
    }
    /** The intent's action name (DeskClock's START_TIMER, say), as NotificationIslandManager reads it. */
    private static String intentName(PendingIntent pending) {
        try { Intent intent=pending==null?null:pending.getIntent(); return intent==null||intent.getAction()==null?"":text(intent.getAction(),1024); }
        catch(Exception e) { return ""; }
    }
    /**
     * Epoch ms the notification's chronometer counts from (or down to): the
     * standard one when it shows it, else the Chronometer of its own layout
     * (DeskClock's timer and stopwatch), as NotificationIslandManager reads it.
     */
    private long[] chronometer(StatusBarNotification sbn, Notification n, Bundle extras) {
        if(extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
            return new long[]{Math.max(0,n.when),extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)?1:0};
        android.widget.Chronometer view=customChronometer(sbn,n);
        if(view==null) return new long[]{0,0};
        return new long[]{Math.max(0,System.currentTimeMillis()+(view.getBase()-SystemClock.elapsedRealtime())),view.isCountDown()?1:0};
    }
    private android.widget.Chronometer customChronometer(StatusBarNotification sbn, Notification n) {
        android.widget.RemoteViews views=n.contentView!=null?n.contentView:n.bigContentView;
        if(views==null) return null;
        try {
            Context app=context.createPackageContext(sbn.getPackageName(),Context.CONTEXT_RESTRICTED);
            return findChronometer(views.apply(app,new android.widget.FrameLayout(context)));
        } catch(Exception e) { return null; }
    }
    private static android.widget.Chronometer findChronometer(android.view.View view) {
        if(view instanceof android.widget.Chronometer) return (android.widget.Chronometer)view;
        if(view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group=(android.view.ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++) { android.widget.Chronometer found=findChronometer(group.getChildAt(i)); if(found!=null) return found; }
        }
        return null;
    }
    /** Notification.CallStyle's call type, for a call notification. */
    private static String callType(Notification n, Bundle extras) {
        if(!Notification.CATEGORY_CALL.equals(n.category)) return "";
        switch(extras.getInt(Notification.EXTRA_CALL_TYPE,0)) {
            case 1: return "incoming";
            case 2: return "ongoing";
            case 3: return "screening";
            default: return "";
        }
    }
    /** RGBA8888 as hex: half the size of a JSON number array. */
    private static String pixels(Drawable drawable,int size) {
        Bitmap bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888);
        drawable.setBounds(0,0,size,size); drawable.draw(new Canvas(bitmap));
        int[] pixels=new int[size*size]; bitmap.getPixels(pixels,0,size,0,0,size,size); bitmap.recycle();
        StringBuilder out=new StringBuilder(size*size*8);
        for(int pixel:pixels) { hex(out,(pixel>>16)&255); hex(out,(pixel>>8)&255); hex(out,pixel&255); hex(out,(pixel>>>24)&255); }
        return out.toString();
    }
    private static void hex(StringBuilder out,int value) { out.append(Character.forDigit(value>>4,16)).append(Character.forDigit(value&15,16)); }
    private static String text(CharSequence source,int max) {
        if(source==null) return "";
        String value=source.toString().replace("\u0000","");
        if(value.length()<=max) return value;
        int end=max; if(Character.isHighSurrogate(value.charAt(end-1))) end--;
        return value.substring(0,end);
    }
    private void command(JSONObject message) {
        try {
            if("media".equals(message.optString("type"))) { mediaCommand(message); return; }
            if("resume".equals(message.optString("type"))) { resume(message.getString("package")); return; }
            if("stop".equals(message.optString("type"))) { activeApps.stop(message.getString("package")); return; }
            // Larks's Do Not Disturb: Android's own sounds and vibrations follow it (the QS tile's priority mode).
            if("nfc".equals(message.optString("type"))) { setNfc(message.getBoolean("on")); return; }
            if("zen".equals(message.optString("type"))) { requestInterruptionFilter(message.getBoolean("on")?INTERRUPTION_FILTER_PRIORITY:INTERRUPTION_FILTER_ALL); return; }
            Entry entry;
            synchronized(lock) { entry=active.get(message.getString("key")); }
            if(entry==null) return;
            String type=message.getString("type");
            // The user swiped away what they saw: SystemUI cancels by key, even when
            // the app has updated the notification since (the host may not have the
            // newest version yet). Dropping the swipe made it come back on that update.
            if(type.equals("dismiss")) { if(entry.sbn.isClearable()) cancelNotification(entry.sbn.getKey()); return; }
            if(!entry.version.equals(message.getString("version"))) return;
            Notification n=entry.sbn.getNotification();
            if(!type.equals("action")) return;
            String action=message.getString("action"); PendingIntent intent=null;
            if(action.startsWith("x-larks-")) { control(entry,action); return; }
            if(action.equals("default")) intent=n.contentIntent;
            else if(action.startsWith("action-") && n.actions!=null) {
                int index=Integer.parseInt(action.substring(7));
                if(index>=0 && index<n.actions.length && n.actions[index].getRemoteInputs()==null) intent=n.actions[index].actionIntent;
            }
            ActivityOptions options=ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
            if(intent==null) {
                Intent launch=action.equals("default")?launchIntent(entry.sbn):null;
                if(launch!=null) context.startActivityAsUser(launch,options.toBundle(),entry.sbn.getUser());
                return;
            }
            intent.send(context,0,null,null,null,null,options.toBundle());
            if(action.equals("default") && (n.flags & Notification.FLAG_AUTO_CANCEL)!=0 && entry.sbn.isClearable()) cancelNotification(entry.sbn.getKey());
        } catch(Exception e) { Log.w(TAG,"Notification action unavailable: "+e.getClass().getSimpleName()); }
    }
    private Intent launchIntent(StatusBarNotification sbn) {
        Intent launch=context.getPackageManager().getLaunchIntentForPackage(sbn.getPackageName());
        if(launch!=null) launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return launch;
    }
    private static void send(DataOutputStream out,JSONObject message) throws Exception {
        byte[] bytes=message.toString().getBytes(StandardCharsets.UTF_8);
        if(bytes.length>MAX_FRAME) throw new IllegalArgumentException("Notification frame too large");
        out.writeInt(bytes.length); out.write(bytes); out.flush();
    }
    private static void closeSocket(HostChannel socket) {
        try { socket.shutdownInput(); } catch(Exception ignored) { }
        try { socket.shutdownOutput(); } catch(Exception ignored) { }
        try { socket.close(); } catch(Exception ignored) { }
    }
    /** NFC for the host's Quick Settings tile: -1 no adapter, 0 off, 1 on (NfcTile). */
    private int nfcState() {
        try {
            android.nfc.NfcAdapter adapter=android.nfc.NfcAdapter.getDefaultAdapter(context);
            return adapter==null ? -1 : adapter.isEnabled() ? 1 : 0;
        } catch(RuntimeException e) { return -1; }
    }
    private void setNfc(boolean on) {
        try {
            android.nfc.NfcAdapter adapter=android.nfc.NfcAdapter.getDefaultAdapter(context);
            if(adapter==null) return;
            // A switch while NFC starts or stops (e.g. right after Android boots) leaves
            // NfcService stuck in "turning on"; AOSP's NfcTile ignores taps then too.
            int state=adapter.getAdapterState();
            if(state==android.nfc.NfcAdapter.STATE_TURNING_ON || state==android.nfc.NfcAdapter.STATE_TURNING_OFF) {
                Log.i(TAG,"NFC switch ignored: adapter is changing state");
                return;
            }
            if(on) adapter.enable(); else adapter.disable();
        } catch(RuntimeException e) { Log.w(TAG,"NFC switch failed: "+e.getClass().getSimpleName()); }
    }
    /** The current user's next alarm clock, in milliseconds since the epoch, or 0 (PhoneStatusBarPolicy.updateAlarm). */
    private long nextAlarm() {
        try {
            AlarmManager.AlarmClockInfo alarm=context.getSystemService(AlarmManager.class).getNextAlarmClock(ActivityManager.getCurrentUser());
            return alarm!=null && alarm.getTriggerTime()>0 ? alarm.getTriggerTime() : 0;
        } catch(Exception e) { return 0; }
    }
    private void disconnect() { connected=false; HostChannel current=socket; if(current!=null) closeSocket(current); synchronized(lock) { lock.notifyAll(); } }
    @Override public void close() { stopped=true; disconnect(); synchronized(lock) { forgetAll(); } try { unregisterAsSystemService(); } catch(Exception ignored) { } }
    public void dump(PrintWriter out) { synchronized(lock) { out.println("LARKSDROID_NOTIFICATIONS_ABI=5; notificationsListening="+listening+" notificationsConnected="+connected+" activeNotifications="+active.size()); } }
}
