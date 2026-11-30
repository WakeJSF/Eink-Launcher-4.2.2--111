package cn.modificator.launcher;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.os.Build;

import androidx.core.graphics.drawable.DrawableCompat;

import java.text.DecimalFormat;
import java.util.Calendar;

/**
 * 通用工具类。
 */
public class Utils {

  private static final String[] SIZE_UNITS = {"bytes", "KB", "MB", "GB", "TB"};
  private static final DecimalFormat SIZE_FORMAT = new DecimalFormat("####.00");
  private static final double SIZE_THRESHOLD = 0.8;

  /** 存储权限请求码（与设置页 REQUEST_PICK_WALLPAPER=10003 区分开） */
  public static final int REQ_STORAGE_PERMISSION = 10004;
  private static Runnable pendingStorageNext;

  private static final String[] CN_AM_PM = {
      "凌晨", "黎明", "早晨", "上午", "中午", "下午", "晚上", "深夜"
  };

  private Utils() {
    // 工具类不可实例化
  }

  /**
   * 给 Drawable 着色。
   */
  public static Drawable tintDrawable(Drawable drawable, ColorStateList colors) {
    final Drawable wrappedDrawable = DrawableCompat.wrap(drawable);
    DrawableCompat.setTintList(wrappedDrawable, colors);
    return wrappedDrawable;
  }

  /**
   * 将文件大小转为可读字符串。
   */
  public static String getReadableFileSize(long size) {
    if (size < 1024 * SIZE_THRESHOLD) {
      return size + SIZE_UNITS[0];
    } else if (size < 1024L * 1024 * SIZE_THRESHOLD) {
      return SIZE_FORMAT.format(size / 1024f) + SIZE_UNITS[1];
    } else if (size < 1024L * 1024 * 1024 * SIZE_THRESHOLD) {
      return SIZE_FORMAT.format(size / 1024f / 1024f) + SIZE_UNITS[2];
    } else if (size < 1024L * 1024 * 1024 * 1024 * SIZE_THRESHOLD) {
      return SIZE_FORMAT.format(size / 1024f / 1024f / 1024f) + SIZE_UNITS[3];
    } else {
      return SIZE_FORMAT.format(size / 1024f / 1024f / 1024f / 1024f) + SIZE_UNITS[4];
    }
  }

  /**
   * dp 转 px。
   */
  public static int dp2Px(Context context, float dp) {
    final float scale = context.getResources().getDisplayMetrics().density;
    return (int) (dp * scale + 0.5f);
  }

  /**
   * 获取中文时段描述（凌晨/黎明/早晨/上午/中午/下午/晚上/深夜）。
   */
  public static String getAMPMCNString(int hours, int ampm) {
    if (ampm == Calendar.AM) {
      if (hours < 5) return CN_AM_PM[0];       // 凌晨
      if (hours < 7) return CN_AM_PM[1];        // 黎明
      if (hours < 9) return CN_AM_PM[2];        // 早晨
      if (hours < 12) return CN_AM_PM[3];       // 上午
      return CN_AM_PM[0];
    } else {
      if (hours == 0 || hours == 12) return CN_AM_PM[4];  // 中午
      if (hours < 6) return CN_AM_PM[5];        // 下午
      if (hours <= 9) return CN_AM_PM[6];       // 晚上
      return CN_AM_PM[7];                        // 深夜
    }
  }

  /**
   * 兼容 Android 13+ 的广播注册。
   * API 33 起需要指定 RECEIVER_EXPORTED / RECEIVER_NOT_EXPORTED。
   * 对于 Android 4.2.2 (API 17)，直接使用旧版 API。
   */
  public static void registerReceiverCompat(Context context, BroadcastReceiver receiver,
                                             IntentFilter filter) {
    // Android 4.2.2 不支持 RECEIVER_EXPORTED，使用旧版 API
    context.registerReceiver(receiver, filter);
  }

  /**
   * 检查存储权限，权限已授予则执行 next。
   * Android 4.2.2 (API 17) 不需要动态权限申请，安装时自动授予。
   */
  public static void checkStoragePermission(Activity activity, Runnable next) {
    // Android 6.0 (API 23) 以上才需要动态权限申请
    // Android 4.2.2 安装时自动授予所有权限
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      String[] permissions = {
          Manifest.permission.READ_EXTERNAL_STORAGE,
          Manifest.permission.WRITE_EXTERNAL_STORAGE
      };
      if (activity.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
          == PackageManager.PERMISSION_DENIED) {
        pendingStorageNext = next;
        activity.requestPermissions(permissions, REQ_STORAGE_PERMISSION);
        return;
      }
    }
    // 直接执行回调
    if (next != null) {
      next.run();
    }
  }

  /**
   * 权限申请结果回来后执行挂起的动作。
   * 由发起请求的 Activity（以及设置 Fragment，兼容未来改为 Fragment 发起）在
   * onRequestPermissionsResult 中调用。
   *
   * @return true 表示这是本工具类发起的请求，调用方无需再处理
   */
  public static boolean handleStoragePermissionResult(int requestCode, int[] grantResults) {
    if (requestCode != REQ_STORAGE_PERMISSION) return false;
    Runnable next = pendingStorageNext;
    pendingStorageNext = null;
    if (next != null && grantResults != null && grantResults.length > 0
        && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
      next.run();
    }
    return true;
  }
}
