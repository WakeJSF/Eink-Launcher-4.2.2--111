package cn.modificator.launcher.widgets;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ImageView;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import cn.modificator.launcher.R;
import cn.modificator.launcher.model.AppDataCenter;
import cn.modificator.launcher.model.IconCache;
import cn.modificator.launcher.model.WifiControl;

/**
 * 负责将应用数据绑定到 {@link LauncherAdapter.ItemViewHolder}，
 * 以及处理点击/长按/卸载/隐藏等交互事件。
 * <p>
 * 与 {@link LauncherAdapter} 协作：Adapter 管理 ViewHolder 池和数据列表，
 * Binder 处理"怎样把数据画到 View 上"以及"用户点了之后做什么"。
 */
public class AppItemBinder {

  // =========================================================================
  // 回调接口
  // =========================================================================

  /** 宿主实现此接口以响应用户交互。 */
  public interface Callback {
    /** 普通模式下点击应用 */
    void onItemClick(ResolveInfo info);

    /** 长按应用 */
    void onItemLongClick(View anchor, ResolveInfo info);

    /** 管理模式下点击卸载 */
    void onItemDeleteClick(ResolveInfo info);

    /** 管理模式下切换隐藏状态 */
    void onItemHideToggle(String packageName, boolean hidden);
  }

  // =========================================================================
  // 字段
  // =========================================================================

  private final PackageManager packageManager;
  private final Context context;
  private final Set<String> hideAppPkg = new HashSet<>();
  private final Handler mainHandler = new Handler(Looper.getMainLooper());
  private final ExecutorService iconLoadExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
    @Override
    public Thread newThread(Runnable r) {
      Thread thread = new Thread(r, "app-icon-loader");
      thread.setPriority(Thread.NORM_PRIORITY - 2);
      return thread;
    }
  });
  private final Set<String> loadingIcons = Collections.synchronizedSet(new HashSet<String>());
  // 同一 cacheKey 正在加载时，翻页后新绑定的 ImageView 登记到这里，
  // 待加载完成一次性回填，避免"新页图标永远空白"的竞态。
  private final Map<String, java.util.List<WeakReference<ImageView>>> pendingIconViews =
      new HashMap<String, java.util.List<WeakReference<ImageView>>>();
  private final AtomicInteger bindGeneration = new AtomicInteger();

  private Callback callback;
  private IconCache iconCache;
  private boolean isDelete = false;

  // 当前绑定的数据（由 Adapter 在 bindAll 时传入）
  private List<ResolveInfo> dataRef;

  // =========================================================================
  // 构造器
  // =========================================================================

  public AppItemBinder(Context context) {
    this.context = context;
    this.packageManager = context.getPackageManager();
  }

  // =========================================================================
  // 外部依赖
  // =========================================================================

  public void setCallback(Callback callback) {
    this.callback = callback;
  }

  public void setIconCache(IconCache iconCache) {
    this.iconCache = iconCache;
  }

  // =========================================================================
  // 管理模式
  // =========================================================================

  public void setDelete(boolean delete) {
    this.isDelete = delete;
  }

  public boolean isDelete() {
    return isDelete;
  }

  // =========================================================================
  // 隐藏应用
  // =========================================================================

  public void setHideAppPkg(Set<String> pkgs) {
    hideAppPkg.clear();
    hideAppPkg.addAll(pkgs);
  }

  public Set<String> getHideAppPkg() {
    return hideAppPkg;
  }

  // =========================================================================
  // 绑定入口（包级可见，由 LauncherAdapter 调用）
  // =========================================================================

  /**
   * 绑定所有 ViewHolder。
   *
   * @param holders ViewHolder 列表
   * @param data    当前页要显示的应用列表
   */
  void bindAll(List<LauncherAdapter.ItemViewHolder> holders, List<ResolveInfo> data) {
    this.dataRef = data;
    final int generation = bindGeneration.incrementAndGet();
    Map<String, File> customIcons = iconCache != null ? iconCache.getCustomIconMap() : null;
    WifiControl.bind(null, customIcons);

    for (int i = 0; i < holders.size(); i++) {
      LauncherAdapter.ItemViewHolder holder = holders.get(i);
      if (i < data.size()) {
        bindItem(holder, i, customIcons, generation);
      } else {
        clearItem(holder);
      }
    }
  }

  /**
   * 更新所有 ViewHolder 的管理模式状态（删除/隐藏按钮可见性）。
   */
  void updateDeleteState(List<LauncherAdapter.ItemViewHolder> holders, List<ResolveInfo> data) {
    for (int i = 0; i < holders.size() && i < data.size(); i++) {
      LauncherAdapter.ItemViewHolder holder = holders.get(i);

      if (!isDelete) {
        holder.menuContainer.setVisibility(View.GONE);
        continue;
      }

      holder.menuContainer.setVisibility(View.VISIBLE);
      String pkg = data.get(i).activityInfo.packageName;

      boolean canDelete = false;
      if (!AppDataCenter.WIFI_PACKAGE_NAME.equals(pkg)
          && !AppDataCenter.LOCK_PACKAGE_NAME.equals(pkg)
          && !AppDataCenter.CLEAR_PACKAGE_NAME.equals(pkg)
          && !AppDataCenter.REFRESH_PACKAGE_NAME.equals(pkg)) {
        try {
          canDelete = (packageManager.getPackageInfo(pkg, 0).applicationInfo.flags
              & ApplicationInfo.FLAG_SYSTEM) == 0;
        } catch (PackageManager.NameNotFoundException ignored) {
        }
      }

      holder.menuDelete.setVisibility(canDelete ? View.VISIBLE : View.GONE);
      holder.menuHide.setSelected(hideAppPkg.contains(pkg));
    }
  }

  /** 供 Dock 使用的静态图标绑定（复用安全解码与缓存逻辑） */
  public void bindDockIcon(ImageView iv, ResolveInfo info, boolean useCustomIcon) {
    if (iv == null || info == null || info.activityInfo == null) return;
    String pkg = info.activityInfo.packageName;
    Map<String, File> customIcons = useCustomIcon && iconCache != null
        ? iconCache.getCustomIconMap() : null;
    if (AppDataCenter.WIFI_PACKAGE_NAME.equals(pkg)) {
      iv.setImageResource(R.drawable.wifi_on);
    } else if (AppDataCenter.LOCK_PACKAGE_NAME.equals(pkg)) {
      loadIcon(iv, pkg, R.drawable.ic_onekeylock, customIcons);
    } else if (AppDataCenter.CLEAR_PACKAGE_NAME.equals(pkg)) {
      loadIcon(iv, pkg, R.drawable.ic_onekeyclear, customIcons);
    } else if (AppDataCenter.REFRESH_PACKAGE_NAME.equals(pkg)) {
      loadIcon(iv, pkg, R.drawable.ic_full_refresh, customIcons);
    } else if (AppDataCenter.SETTINGS_PACKAGE_NAME.equals(pkg)) {
      loadIcon(iv, pkg, R.drawable.navibar_icon_settings_highlight, customIcons);
    } else {
      // 自定义图标映射按包名索引（与主网格一致）；缓存键仍用组件名，保持两者缓存共享。
      // 之前这里传 componentKey 去查 map，永远匹配不到文件名，导致 Dock 不显示自定义图标。
      loadIcon(iv, pkg, info, customIcons);
    }
  }

  /** 供 Dock 使用的标签，虚拟项返回应用内字符串 */
  public CharSequence getDockLabel(ResolveInfo info) {
    if (info == null || info.activityInfo == null) return "";
    String pkg = info.activityInfo.packageName;
    // 虚拟项统一走安全 helper：用 context.getString 读取本应用资源，
    // 避免旧代码 getText("cn.modificator.launcher",...) 与 applicationId 不符导致空标签。
    if (AppDataCenter.LOCK_PACKAGE_NAME.equals(pkg)
        || AppDataCenter.CLEAR_PACKAGE_NAME.equals(pkg)
        || AppDataCenter.REFRESH_PACKAGE_NAME.equals(pkg)
        || AppDataCenter.SETTINGS_PACKAGE_NAME.equals(pkg)
        || AppDataCenter.WIFI_PACKAGE_NAME.equals(pkg)) {
      return AppDataCenter.getSafeLabel(info, context, packageManager);
    }
    return iconCache != null
        ? iconCache.getLabel(pkg, info, packageManager)
        : info.loadLabel(packageManager);
  }

  // =========================================================================
  // 单项绑定
  // =========================================================================

  private void bindItem(LauncherAdapter.ItemViewHolder holder, int position,
                         Map<String, File> customIcons, int generation) {
    ResolveInfo info = dataRef.get(position);
    String pkg = info.activityInfo.packageName;

    // —— 图标 & 标签 ——
    if (AppDataCenter.WIFI_PACKAGE_NAME.equals(pkg)) {
      WifiControl.bind(holder.itemView, customIcons);
    } else if (AppDataCenter.LOCK_PACKAGE_NAME.equals(pkg)) {
      loadIcon(holder.appImage, pkg, R.drawable.ic_onekeylock, customIcons);
      holder.appName.setText(R.string.item_lockscreen);
    } else if (AppDataCenter.CLEAR_PACKAGE_NAME.equals(pkg)) {
      loadIcon(holder.appImage, pkg, R.drawable.ic_onekeyclear, customIcons);
      holder.appName.setText(R.string.item_clear);
    } else if (AppDataCenter.REFRESH_PACKAGE_NAME.equals(pkg)) {
      loadIcon(holder.appImage, pkg, R.drawable.ic_full_refresh, customIcons);
      holder.appName.setText(R.string.item_refresh);
    } else if (AppDataCenter.SETTINGS_PACKAGE_NAME.equals(pkg)) {
      loadIcon(holder.appImage, pkg, R.drawable.navibar_icon_settings_highlight, customIcons);
      holder.appName.setText(R.string.item_settings);
    } else {
      loadIconAsync(holder.appImage, componentKey(info), info, customIcons, generation);
      holder.appName.setText(iconCache != null
          ? iconCache.getLabel(pkg, info, packageManager)
          : info.loadLabel(packageManager));
    }

    // —— 监听器（通过 tag 传递 position，复用单例监听器） ——
    holder.itemView.setTag(position);
    holder.itemView.setOnClickListener(clickListener);
    holder.itemView.setOnLongClickListener(longClickListener);
    holder.menuDelete.setTag(position);
    holder.menuDelete.setOnClickListener(deleteClickListener);
    holder.menuHide.setTag(position);
    holder.menuHide.setOnClickListener(hideClickListener);

    holder.itemView.setVisibility(View.VISIBLE);
    holder.itemView.setAlpha(1);
  }

  private void clearItem(LauncherAdapter.ItemViewHolder holder) {
    holder.appName.setText("");
    holder.appImage.setImageDrawable(null);
    holder.itemView.setOnClickListener(null);
    holder.itemView.setOnLongClickListener(null);
    holder.menuDelete.setOnClickListener(null);
    holder.menuHide.setOnClickListener(null);
    holder.itemView.setAlpha(0);
  }

  // =========================================================================
  // 图标加载
  // =========================================================================

  private void loadIcon(ImageView iv, String pkg, int defaultRes,
                         Map<String, File> customIcons) {
    File custom = customIcons != null ? customIcons.get(pkg) : null;
    if (custom != null) {
      setCustomIcon(iv, custom, pkg);
    } else {
      iv.setImageResource(defaultRes);
    }
  }

  private void loadIcon(ImageView iv, String pkg, ResolveInfo info,
                          Map<String, File> customIcons) {
    File custom = customIcons != null ? customIcons.get(pkg) : null;
    if (custom != null) {
      setCustomIcon(iv, custom, componentKey(info));
    } else {
      Drawable icon = iconCache != null
          ? iconCache.getIcon(componentKey(info), info, packageManager)
          : info.loadIcon(packageManager);
      iv.setImageDrawable(icon);
    }
  }

  private void loadIconAsync(final ImageView iv, final String cacheKey, final ResolveInfo info,
                             Map<String, File> customIcons, final int generation) {
    final String pkg = info.activityInfo.packageName;
    File custom = customIcons != null ? customIcons.get(pkg) : null;
    if (custom != null) {
      iv.setTag(R.id.appImage, cacheKey);
      setCustomIcon(iv, custom, cacheKey);
      return;
    }

    iv.setTag(R.id.appImage, cacheKey);
    Drawable cached = iconCache != null ? iconCache.getCachedIcon(cacheKey) : null;
    if (cached != null) {
      iv.setImageDrawable(cached);
      return;
    }
    iv.setImageDrawable(null);
    if (!loadingIcons.add(cacheKey)) {
      // 该图标已有任务在加载（常见于快速翻页）。登记当前 View 为等待者，
      // 加载完成后统一回填，避免新页 cell 一直是空白。
      synchronized (pendingIconViews) {
        java.util.List<WeakReference<ImageView>> waiters = pendingIconViews.get(cacheKey);
        if (waiters == null) {
          waiters = new ArrayList<WeakReference<ImageView>>();
          pendingIconViews.put(cacheKey, waiters);
        }
        waiters.add(new WeakReference<ImageView>(iv));
      }
      return;
    }
    iconLoadExecutor.execute(new Runnable() {
      @Override
      public void run() {
        try {
          final Drawable icon = iconCache != null
              ? iconCache.getIcon(cacheKey, info, packageManager)
              : info.loadIcon(packageManager);
          mainHandler.post(new Runnable() {
            @Override
            public void run() {
              // 回填发起加载的 View：仅当该 cell 仍绑定同一组件时才设置，
              // 防止旧页结果覆盖新页内容。
              Object boundPackage = iv.getTag(R.id.appImage);
              if (cacheKey.equals(boundPackage)) {
                iv.setImageDrawable(icon);
              }
              // 回填所有等待同一图标的 View（快速翻页时新绑定的 cell）。
              synchronized (pendingIconViews) {
                java.util.List<WeakReference<ImageView>> waiters = pendingIconViews.remove(cacheKey);
                if (waiters != null) {
                  for (WeakReference<ImageView> ref : waiters) {
                    ImageView waiting = ref.get();
                    if (waiting == null) continue;
                    if (cacheKey.equals(waiting.getTag(R.id.appImage))) {
                      waiting.setImageDrawable(icon);
                    }
                  }
                }
              }
            }
          });
        } finally {
          loadingIcons.remove(cacheKey);
        }
      }
    });
  }

  private String componentKey(ResolveInfo info) {
    if (info == null || info.activityInfo == null) return "";
    return info.activityInfo.packageName + "/" + info.activityInfo.name;
  }

  private void setCustomIcon(ImageView view, File file, String componentKey) {
    // 获取目标尺寸，限制最大解码大小以避免 OOM
    int target = Math.max(64, Math.max(view.getWidth(), view.getHeight()));
    if (target <= 64) target = 128;  // Android 4.2.2 降低默认值

    // 缓存键必须包含文件路径：不同图标包里同名/同 mtime 的图不能互相命中
    String customCacheKey = componentKey + "#custom#" + file.getAbsolutePath()
        + "#" + file.lastModified() + "#" + target;
    // 先查缓存：命中即返回，避免命中时也做一次 decodeFile 读尺寸（翻页时反复文件 IO）。
    Drawable cached = iconCache != null ? iconCache.getCachedIcon(customCacheKey) : null;
    if (cached != null) {
      view.setImageDrawable(cached);
      return;
    }

    // 仅未命中时才读取原图尺寸计算采样率
    BitmapFactory.Options bounds = new BitmapFactory.Options();
    bounds.inJustDecodeBounds = true;
    BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);

    int sample = 1;
    while (bounds.outWidth / sample > target * 2 || bounds.outHeight / sample > target * 2) {
      sample <<= 1;
      if (sample >= 16) break;  // 限制最大采样率
    }

    BitmapFactory.Options options = new BitmapFactory.Options();
    options.inSampleSize = sample;
    // 使用 RGB_565 节省一半内存，Android 4.2.2 完全支持
    options.inPreferredConfig = Bitmap.Config.RGB_565;
    options.inDither = true;  // 启用抖动，改善低色彩深度显示效果

    Bitmap bitmap = null;
    try {
      bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
    } catch (OutOfMemoryError e) {
      android.util.Log.w("AppItemBinder", "OOM when decoding custom icon: " + file.getName());
    } catch (Throwable t) {
      android.util.Log.w("AppItemBinder", "decode custom icon failed: " + file.getName(), t);
    }

    if (bitmap != null) {
      Drawable drawable = new BitmapDrawable(view.getResources(), bitmap);
      if (iconCache != null) iconCache.putIcon(customCacheKey, drawable);
      view.setImageDrawable(drawable);
    } else {
      // 解码失败时清空，不再用 setImageURI（大图直接解码正是 OOM 根源）。
      view.setImageDrawable(null);
    }
  }

  /**
   * 优雅关闭线程池
   */
  public void shutdown() {
    bindGeneration.incrementAndGet();
    loadingIcons.clear();
    synchronized (pendingIconViews) {
      pendingIconViews.clear();
    }
    mainHandler.removeCallbacksAndMessages(null);

    // 优雅关闭，等待最多 5 秒
    iconLoadExecutor.shutdown();
    try {
      if (!iconLoadExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
        iconLoadExecutor.shutdownNow();
      }
    } catch (InterruptedException e) {
      iconLoadExecutor.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }

  // =========================================================================
  // 点击监听器（单例 + tag 传递位置）
  // =========================================================================

  private final View.OnClickListener clickListener = new View.OnClickListener() {
    @Override
    public void onClick(View v) {
      if (callback == null || dataRef == null) return;
      int pos = (int) v.getTag();
      if (pos >= dataRef.size()) return;
      if (isDelete) {
        callback.onItemDeleteClick(dataRef.get(pos));
      } else {
        callback.onItemClick(dataRef.get(pos));
      }
    }
  };

  private final View.OnLongClickListener longClickListener = new View.OnLongClickListener() {
    @Override
    public boolean onLongClick(View v) {
      if (callback == null || dataRef == null) return false;
      int pos = (int) v.getTag();
      if (pos >= dataRef.size()) return false;
      callback.onItemLongClick(v, dataRef.get(pos));
      return true;
    }
  };

  private final View.OnClickListener deleteClickListener = new View.OnClickListener() {
    @Override
    public void onClick(View v) {
      if (callback == null || dataRef == null) return;
      int pos = (int) v.getTag();
      if (pos >= dataRef.size()) return;
      callback.onItemDeleteClick(dataRef.get(pos));
    }
  };

  private final View.OnClickListener hideClickListener = new View.OnClickListener() {
    @Override
    public void onClick(View v) {
      if (dataRef == null) return;
      int pos = (int) v.getTag();
      if (pos >= dataRef.size()) return;
      String pkg = dataRef.get(pos).activityInfo.packageName;
      boolean hidden;
      if (hideAppPkg.contains(pkg)) {
        hideAppPkg.remove(pkg);
        hidden = false;
      } else {
        hideAppPkg.add(pkg);
        hidden = true;
      }
      v.setSelected(hidden);
      if (callback != null) {
        callback.onItemHideToggle(pkg, hidden);
      }
    }
  };
}
