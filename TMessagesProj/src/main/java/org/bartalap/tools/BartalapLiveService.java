package org.bartalap.tools;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.app.NotificationCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.voip.VideoCapturerDevice;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.ShareAlert;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.Stories.LivePlayer;

import java.util.Locale;

/**
 * Bartalap: helpers for the native Telegram Live (live story).
 *  - Screen share: swaps the live camera for the phone screen (MediaProjection) and keeps a
 *    foreground service running so the live continues while the user is in other apps.
 *  - Floating comments: while the app is in the background, new live comments pop up on top
 *    of whatever app is open.
 *  - Live notice: send "I'm live" with the link to chosen chats, or to any other app.
 */
public class BartalapLiveService extends Service implements NotificationCenter.NotificationCenterDelegate {

    public static final int REQ_SCREEN = 7521;
    private static final int NOTIF_ID = 47521;
    private static final String CHANNEL = "bartalap_live";
    private static final String KEY_AUTO_NOTICE = "live_auto_notice";
    private static final String KEY_FLOAT_COMMENTS = "live_float_comments";

    private static BartalapLiveService instance;
    private static boolean pendingScreen;

    private int account = -1;
    private LinearLayout overlay;
    private WindowManager wm;

    // ------------------------------------------------------------------ public helpers

    private static SharedPreferences prefs() {
        return AiClient.prefs();
    }

    public static boolean isAutoNotice() {
        return prefs().getBoolean(KEY_AUTO_NOTICE, false);
    }

    public static void setAutoNotice(boolean on) {
        prefs().edit().putBoolean(KEY_AUTO_NOTICE, on).apply();
    }

    public static boolean isFloatComments() {
        return prefs().getBoolean(KEY_FLOAT_COMMENTS, true);
    }

    public static void setFloatComments(boolean on) {
        prefs().edit().putBoolean(KEY_FLOAT_COMMENTS, on).apply();
    }

    public static boolean isScreenSharing() {
        LivePlayer p = LivePlayer.recording;
        return p != null && p.isScreenSharing();
    }

    /** Asks Android for screen-capture permission; the result comes back to LaunchActivity. */
    public static void startScreenShare(Activity a) {
        LivePlayer p = LivePlayer.recording;
        if (a == null || p == null || !p.isOutgoing()) {
            toast("আগে লাইভ শুরু করুন");
            return;
        }
        if (Build.VERSION.SDK_INT < 21) {
            toast("এই ফোনে স্ক্রিন শেয়ার চলে না");
            return;
        }
        try {
            MediaProjectionManager m = (MediaProjectionManager) a.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            a.startActivityForResult(m.createScreenCaptureIntent(), REQ_SCREEN);
        } catch (Throwable e) {
            FileLog.e(e);
            toast("স্ক্রিন শেয়ার চালু করা যায়নি");
        }
    }

    public static void stopScreenShare() {
        LivePlayer p = LivePlayer.recording;
        if (p != null) {
            p.setScreenSharing(false);
        }
        stopSelfSafe();
        toast("আবার ক্যামেরায় ফিরে এসেছে");
    }

    /** Called by LaunchActivity.onActivityResult for REQ_SCREEN. */
    public static void onScreenPermission(Activity a, int resultCode, Intent data) {
        if (resultCode != Activity.RESULT_OK || data == null) {
            toast("স্ক্রিন শেয়ারের অনুমতি দেওয়া হয়নি");
            return;
        }
        if (LivePlayer.recording == null) {
            toast("লাইভ চালু নেই");
            return;
        }
        VideoCapturerDevice.mediaProjectionPermissionResultData = data;
        pendingScreen = true;
        try {
            Intent i = new Intent(a, BartalapLiveService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                a.startForegroundService(i);
            } else {
                a.startService(i);
            }
        } catch (Throwable e) {
            FileLog.e(e);
            pendingScreen = false;
            toast("স্ক্রিন শেয়ার চালু করা যায়নি");
            return;
        }
        if (isFloatComments() && Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(a)) {
            AlertDialog.Builder b = new AlertDialog.Builder(a);
            b.setTitle("কমেন্ট পপআপ");
            b.setMessage("অন্য অ্যাপে থাকার সময় লাইভের কমেন্ট উপরে পপআপ হয়ে দেখাতে \"অন্য অ্যাপের উপরে দেখান\" অনুমতি দিন।");
            b.setPositiveButton("অনুমতি দিন", (d, w) -> {
                try {
                    a.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + a.getPackageName())));
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            });
            b.setNegativeButton("পরে", null);
            b.show();
        }
    }

    /** Called from LivePlayer.destroy() for the outgoing (own) live. */
    public static void onLiveEnded() {
        pendingScreen = false;
        stopSelfSafe();
    }

    private static void stopSelfSafe() {
        AndroidUtilities.runOnUIThread(() -> {
            if (instance != null) {
                instance.stopSelf();
            }
        });
    }

    // ------------------------------------------------------------------ notice / share

    public static String liveLink(int account, long dialogId) {
        try {
            if (dialogId == 0) dialogId = UserConfig.getInstance(account).getClientUserId();
            if (dialogId > 0) {
                TLRPC.User u = MessagesController.getInstance(account).getUser(dialogId);
                String un = UserObject.getPublicUsername(u);
                if (!TextUtils.isEmpty(un)) return String.format(Locale.US, "https://t.me/%s/s/live", un);
            } else {
                TLRPC.Chat c = MessagesController.getInstance(account).getChat(-dialogId);
                String un = ChatObject.getPublicUsername(c);
                if (!TextUtils.isEmpty(un)) return String.format(Locale.US, "https://t.me/%s/s/live", un);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return null;
    }

    public static String noticeText(int account, long dialogId) {
        String link = liveLink(account, dialogId);
        if (link != null) {
            return "আমি এখন লাইভে আছি! এখনই দেখতে এখানে চাপুন:\n" + link;
        }
        return "আমি এখন Telegram-এ লাইভে আছি! আমার প্রোফাইলে ঢুকে প্রোফাইল ছবিতে চাপ দিলেই লাইভ দেখতে পাবেন।";
    }

    /** Opens the chat picker: tick as many chats/groups/channels as you want and send the notice. */
    public static void sendNotice(BaseFragment fragment, int account, long dialogId) {
        if (fragment == null || fragment.getParentActivity() == null) return;
        String text = noticeText(account, dialogId);
        ShareAlert alert = ShareAlert.createShareAlert(fragment.getParentActivity(), null, text, false, liveLink(account, dialogId), false);
        fragment.showDialog(alert);
    }

    /** Shares the live notice to any app (WhatsApp, Facebook, Messenger, SMS...). */
    public static void shareToApps(Activity a, int account, long dialogId) {
        if (a == null) return;
        try {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TEXT, noticeText(account, dialogId));
            a.startActivity(Intent.createChooser(i, "লাইভ শেয়ার করুন"));
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Called right after a live starts. */
    public static void onLiveStarted(int account, long dialogId) {
        if (!isAutoNotice()) return;
        AndroidUtilities.runOnUIThread(() -> {
            BaseFragment f = LaunchActivity.getSafeLastFragment();
            if (f != null) sendNotice(f, account, dialogId);
        }, 1500);
    }

    // ------------------------------------------------------------------ service

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        instance = this;
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable e) {
            FileLog.e(e);
            pendingScreen = false;
            toast("স্ক্রিন শেয়ার চালু করা যায়নি");
            stopSelf();
            return START_NOT_STICKY;
        }
        LivePlayer p = LivePlayer.recording;
        if (p == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (account != p.currentAccount) {
            if (account >= 0) {
                NotificationCenter.getInstance(account).removeObserver(this, NotificationCenter.liveStoryMessageUpdate);
            }
            account = p.currentAccount;
            NotificationCenter.getInstance(account).addObserver(this, NotificationCenter.liveStoryMessageUpdate);
        }
        if (pendingScreen) {
            pendingScreen = false;
            try {
                p.setScreenSharing(true);
                toast("স্ক্রিন শেয়ার চালু হয়েছে। এখন যেকোনো অ্যাপে যান, সবাই আপনার স্ক্রিন দেখবে");
            } catch (Throwable e) {
                FileLog.e(e);
                toast("স্ক্রিন শেয়ার চালু করা যায়নি");
            }
        }
        return START_NOT_STICKY;
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "লাইভ স্ক্রিন শেয়ার", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, LaunchActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        return new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.notification)
                .setContentTitle("আপনি লাইভে আছেন")
                .setContentText("স্ক্রিন শেয়ার চলছে। Bartalap-এ ফিরতে চাপুন")
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }

    @Override
    public void onDestroy() {
        if (account >= 0) {
            NotificationCenter.getInstance(account).removeObserver(this, NotificationCenter.liveStoryMessageUpdate);
        }
        removeOverlay();
        if (instance == this) instance = null;
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------------ floating comments

    @Override
    public void didReceivedNotification(int id, int acc, Object... args) {
        if (id != NotificationCenter.liveStoryMessageUpdate || args.length < 3) return;
        if ((boolean) args[2]) return; // history, not a new comment
        if (!(args[1] instanceof TL_update.TL_updateGroupCallMessage)) return;
        LivePlayer p = LivePlayer.recording;
        if (p == null || p.getCallId() != (long) args[0]) return;
        if (!isFloatComments() || !ApplicationLoader.mainInterfacePaused) return;
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) return;
        TL_update.TL_updateGroupCallMessage u = (TL_update.TL_updateGroupCallMessage) args[1];
        if (u.message == null || u.message.message == null) return;
        long from = DialogObject.getPeerDialogId(u.message.from_id);
        if (from == UserConfig.getInstance(acc).getClientUserId()) return;
        String name;
        if (from > 0) {
            name = UserObject.getUserName(MessagesController.getInstance(acc).getUser(from));
        } else {
            TLRPC.Chat c = MessagesController.getInstance(acc).getChat(-from);
            name = c != null ? c.title : "";
        }
        String text = u.message.message.text;
        if (TextUtils.isEmpty(text)) return;
        showComment(name, text, u.message.paid_message_stars);
    }

    private void showComment(String name, String text, long stars) {
        try {
            if (overlay == null) {
                wm = (WindowManager) getSystemService(WINDOW_SERVICE);
                overlay = new LinearLayout(this);
                overlay.setOrientation(LinearLayout.VERTICAL);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT);
                lp.gravity = Gravity.TOP;
                lp.y = AndroidUtilities.dp(36);
                wm.addView(overlay, lp);
            }
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            int pad = AndroidUtilities.dp(12);
            card.setPadding(pad, AndroidUtilities.dp(8), pad, AndroidUtilities.dp(9));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(AndroidUtilities.dp(16));
            bg.setColor(stars > 0 ? 0xEE7A4A00 : 0xE6101828);
            bg.setStroke(AndroidUtilities.dp(1), stars > 0 ? 0xFFFFC53D : 0x553B82F6);
            card.setBackground(bg);

            TextView nameView = new TextView(this);
            nameView.setTextColor(stars > 0 ? 0xFFFFD666 : 0xFF60A5FA);
            nameView.setTextSize(13);
            nameView.setTypeface(Typeface.DEFAULT_BOLD);
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            nameView.setText(stars > 0 ? name + "  ·  " + stars + " Stars" : name);
            card.addView(nameView);

            TextView textView = new TextView(this);
            textView.setTextColor(0xFFFFFFFF);
            textView.setTextSize(15);
            textView.setMaxLines(4);
            textView.setEllipsize(TextUtils.TruncateAt.END);
            textView.setText(text);
            card.addView(textView);

            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            clp.setMargins(AndroidUtilities.dp(12), AndroidUtilities.dp(4), AndroidUtilities.dp(12), AndroidUtilities.dp(2));
            card.setAlpha(0f);
            card.setTranslationY(-AndroidUtilities.dp(20));
            overlay.addView(card, clp);
            while (overlay.getChildCount() > 4) {
                overlay.removeViewAt(0);
            }
            card.animate().alpha(1f).translationY(0).setDuration(220).start();
            AndroidUtilities.runOnUIThread(() -> card.animate().alpha(0f).setDuration(300).withEndAction(() -> {
                if (overlay != null) {
                    overlay.removeView(card);
                }
            }).start(), 7000);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private void removeOverlay() {
        try {
            if (overlay != null && wm != null) {
                wm.removeView(overlay);
            }
        } catch (Throwable ignored) {
        }
        overlay = null;
    }

    private static void toast(String s) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                Toast.makeText(ApplicationLoader.applicationContext, s, Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
            }
        });
    }
}
