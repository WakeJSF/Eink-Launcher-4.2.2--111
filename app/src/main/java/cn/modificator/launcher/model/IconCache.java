package cn.modificator.launcher.model;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.os.Environment;
import android.util.LruCache;

import java.io.File;
import java.io.FilenameFilter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 应用图标、标签的内存缓存，以及自定义图标替换映射管理。
 * <ul>
 *   <li>{@link #getIcon} / {@link #getLabel} —— 带缓存的图标 / 标签加载</li>
 *   <li>{@link #refreshCustomIcons} —— 扫描外部存储中的自定义图标文件</li>
 *   <li>{@link #markDirty()} —— 标记需要重新扫描文件系统</li>
 *   <li>{@link #clearAppCache()} —— 应用安装/卸载后清除缓存</li>
 * </ul>
 */
public class IconCache {

  private static final String ICON_DIR = "E-Ink Launcher" + File.separator + "icon";

  /** 只把常见图片当作自定义图标，避免子目录/无关文件污染映射 */
  private static final String[] IMAGE_EXT = {".png", ".jpg", ".jpeg", ".webp", ".bmp",
      ".PNG", ".JPG", ".JPEG", ".WEBP", ".BMP"};

  // Keep only the icons needed by the current/nearby pages.  An unbounded map
  // retains every Drawable ever seen until the process dies.
  //
  // 根据设备内存动态调整缓存大小，避免 Android 4.2.2 低端设备 OOM
  private final LruCache<String, Drawable> drawableCache;

  private final Map<String, CharSequence> labelCache = new HashMap<>();
  private final Map<String, File> customIconMap = new HashMap<>();
  private boolean dirty = true;

  /**
   * 根据设备内存计算合适的缓存大小
   */
  private static int calculateCacheSize(Context context) {
    try {
      ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
      if (am != null) {
        int memoryClass = am.getMemoryClass();
        // 低端设备（内存 <= 16MB）使用较小的缓存
        return memoryClass <= 16 ? 24 : 48;
      }
    } catch (Exception e) {
      // 获取内存信息失败时使用默认值
    }
    return 48;
  }

  public IconCache(Context context) {
    this.drawableCache = new LruCache<String, Drawable>(calculateCacheSize(context)) {
      @Override
      protected int sizeOf(String key, Drawable value) {
        return 1;
      }
    };
  }

  // =========================================================================
  // 自定义图标
  // =========================================================================

  /** 标记自定义图标映射为脏，下次 {@link #refreshCustomIcons} 时重新扫描 */
  public void markDirty() {
    dirty = true;
  }

  /** 兼容旧调用：等价于使用默认图标包（icon 根目录下的散图） */
  public boolean refreshCustomIcons(boolean hasExternalStorage, boolean showCustomIcon) {
    return refreshCustomIcons(hasExternalStorage, showCustomIcon, "");
  }

  /**
   * 如有必要，重新扫描自定义图标目录。
   *
   * @param hasExternalStorage 外部存储是否已挂载
   * @param showCustomIcon     是否启用「显示自定义图标」
   * @param iconPack           图标包子文件夹名；空串表示根目录散图（默认）
   * @return true 表示映射发生变化
   */
  public boolean refreshCustomIcons(boolean hasExternalStorage, boolean showCustomIcon,
                                    String iconPack) {
    if (!dirty) return false;
    Map<String, File> previous = new HashMap<>(customIconMap);
    customIconMap.clear();

    if (hasExternalStorage && showCustomIcon) {
      File root = ensureIconDirectory();
      File target = getIconPackDirectory(iconPack);
      if (!target.exists() || !target.isDirectory()) {
        // 选中的图标包被删除/改名时安全回退到根目录散图，避免整屏图标变默认
        target = root;
      }
      File[] files = target.listFiles();
      if (files != null) {
        for (File file : files) {
          if (!file.isFile()) continue;          // 跳过子文件夹（图标包目录）
          String name = file.getName();
          if (!isImageFile(name)) continue;      // 只收图片文件
          int dot = name.lastIndexOf('.');
          customIconMap.put(dot > 0 ? name.substring(0, dot) : name, file);
        }
      }
    }
    dirty = false;
    return !previous.equals(customIconMap);
  }

  private static boolean isImageFile(String name) {
    for (String ext : IMAGE_EXT) {
      if (name.endsWith(ext)) return true;
    }
    return false;
  }

  /** 确保 icon 根目录存在，方便用户放文件；失败时仍返回该 File */
  public static File ensureIconDirectory() {
    File dir = getIconDirectory();
    if (!dir.exists()) {
      try {
        dir.mkdirs();
      } catch (Exception ignored) {
      }
    }
    return dir;
  }

  /** 图标包根目录（所有图标包子文件夹的父目录） */
  public static File getIconPackRoot() {
    return getIconDirectory();
  }

  /** 文件夹名合法性：禁止路径穿越与隐藏目录 */
  public static boolean isValidIconPackName(String name) {
    if (name == null || name.length() == 0) return false;
    if (name.startsWith(".")) return false;
    return name.indexOf('/') < 0 && name.indexOf('\\') < 0;
  }

  /** 指定图标包的目录；空名字或非法名字时返回根目录 */
  public static File getIconPackDirectory(String packName) {
    if (!isValidIconPackName(packName)) return getIconDirectory();
    return new File(getIconDirectory(), packName);
  }

  /** 列出 icon 目录下所有子文件夹（每个 = 一个图标包），按名称排序 */
  public static List<File> listIconPacks() {
    List<File> result = new ArrayList<File>();
    File root = ensureIconDirectory();
    File[] files = root.listFiles(new FilenameFilter() {
      @Override
      public boolean accept(File parent, String name) {
        if (!isValidIconPackName(name)) return false;
        return new File(parent, name).isDirectory();
      }
    });
    if (files != null) {
      result.addAll(Arrays.asList(files));
      Collections.sort(result, new Comparator<File>() {
        @Override
        public int compare(File a, File b) {
          return a.getName().compareToIgnoreCase(b.getName());
        }
      });
    }
    return result;
  }

  public static File getIconDirectory() {
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.KITKAT) {
      return new File(
          Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), ICON_DIR);
    }
    return new File(Environment.getExternalStorageDirectory(), ICON_DIR);
  }

  /** 获取指定包名的自定义图标文件，不存在时返回 null */
  public File getCustomIcon(String packageName) {
    return customIconMap.get(packageName);
  }

  /** 获取完整的自定义图标映射（包名 → 文件），供 WifiControl 使用 */
  public Map<String, File> getCustomIconMap() {
    return Collections.unmodifiableMap(customIconMap);
  }

  // =========================================================================
  // 应用图标 & 标签缓存
  // =========================================================================

  public Drawable getCachedIcon(String packageName) {
    return drawableCache.get(packageName);
  }

  public void putIcon(String cacheKey, Drawable drawable) {
    if (cacheKey != null && drawable != null) {
      drawableCache.put(cacheKey, drawable);
    }
  }

  /** 带缓存的图标加载 */
  public Drawable getIcon(String packageName, ResolveInfo info, PackageManager pm) {
    Drawable cached = getCachedIcon(packageName);
    if (cached != null) {
      return cached;
    }
    Drawable loaded = info.loadIcon(pm);
    cached = drawableCache.get(packageName);
    if (cached == null) {
      drawableCache.put(packageName, loaded);
      cached = loaded;
    }
    return cached;
  }

  /** 带缓存的标签加载 */
  public CharSequence getLabel(String packageName, ResolveInfo info, PackageManager pm) {
    synchronized (labelCache) {
      CharSequence cached = labelCache.get(packageName);
      if (cached != null) {
        return cached;
      }
    }
    CharSequence loaded = info.nonLocalizedLabel != null ? info.nonLocalizedLabel : info.loadLabel(pm);
    synchronized (labelCache) {
      CharSequence cached = labelCache.get(packageName);
      if (cached == null) {
        labelCache.put(packageName, loaded);
        cached = loaded;
      }
      return cached;
    }
  }

  /** 清除图标和标签缓存（应用安装/卸载时调用） */
  public void clearAppCache() {
    drawableCache.evictAll();
    synchronized (labelCache) {
      labelCache.clear();
    }
  }

  /** 清除图标 Drawable 缓存（显示自定义图标开关切换时调用）。 */
  public void clearIconCache() {
    drawableCache.evictAll();
  }

  /** Release the least recently used icons under memory pressure. */
  public void trimMemory(int level) {
    if (level >= 40) {
      // evictAll is available on every supported API and avoids retaining
      // large bitmap-backed Drawables during a moderate memory warning.
      drawableCache.evictAll();
    }
  }
}
