package app.fastnotes;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.net.ssl.SSLException;
import org.json.JSONException;

final class AppUpdates {
  private static final String REPO = "Ux1ew1/Mimohodom";
  private static final String RELEASES = "https://api.github.com/repos/" + REPO + "/releases";
  private static final String DOWNLOADS = "https://github.com/" + REPO + "/releases/";
  private static final long REUSE_MS = 5 * 60_000L;
  private static final long FALLBACK_MS = 6 * 60 * 60_000L;
  private static final List<String> HOSTS = Arrays.asList("api.github.com", "github.com",
      "release-assets.githubusercontent.com", "objects.githubusercontent.com",
      "github-releases.githubusercontent.com");

  private AppUpdates() {}

  enum DownloadStage { CONNECTING, RETRYING, DOWNLOADING, VERIFYING }

  @FunctionalInterface
  interface DownloadProgress {
    void update(DownloadStage stage, long downloaded);
  }

  @FunctionalInterface
  interface FeedReader {
    String read(String url, int limit) throws IOException;
  }

  static AppUpdateManifest check(Context context, long installed) throws IOException, JSONException {
    return check(context.getSharedPreferences("app-updates", Context.MODE_PRIVATE), installed,
        System.currentTimeMillis(), AppUpdates::read);
  }

  static AppUpdateManifest check(SharedPreferences cache, long installed, long now, FeedReader reader)
      throws IOException, JSONException {
    long age = now - cache.getLong("checkedAt", 0L);
    AppUpdateManifest saved = age >= 0 && age < FALLBACK_MS ? cachedUpdate(cache, installed) : null;
    if (saved != null && age < REUSE_MS) return saved;

    AppUpdateManifest found;
    try {
      found = check(reader);
    } catch (IOException e) {
      if (saved != null) return saved;
      throw e;
    }
    if (found != null && found.versionCode() > installed)
      cache.edit().putString("manifest", found.json()).putLong("checkedAt", now).apply();
    else
      cache.edit().remove("manifest").remove("checkedAt").apply();
    return found;
  }

  private static AppUpdateManifest cachedUpdate(SharedPreferences cache, long installed) {
    String data = cache.getString("manifest", "");
    if (data.isEmpty()) return null;
    try {
      AppUpdateManifest update = AppUpdateManifest.parseLatest(data);
      return update.versionCode() > installed ? update : null;
    } catch (JSONException e) {
      return null;
    }
  }

  static AppUpdateManifest check(FeedReader reader) throws IOException, JSONException {
    try {
      return AppUpdateManifest.parseLatest(
          reader.read(DOWNLOADS + "latest/download/" + AppUpdateManifest.ASSET, 4096));
    } catch (IOException | JSONException direct) {
      try {
        // A desktop release can be marked latest without carrying an Android manifest.
        String tag = AppUpdateManifest.latestAndroidTag(reader.read(RELEASES + "?per_page=20", 512 * 1024));
        return tag.isEmpty() ? null
            : AppUpdateManifest.parse(tag, reader.read(asset(tag, AppUpdateManifest.ASSET), 4096));
      } catch (IOException | JSONException fallback) {
        if (fallback != direct) fallback.addSuppressed(direct);
        throw fallback;
      }
    }
  }

  private static String asset(String tag, String name) {
    return DOWNLOADS + "download/" + tag + "/" + name;
  }

  private static HttpURLConnection open(String address) throws IOException {
    try {
      return connect(address);
    } catch (IOException e) {
      if (!interruptedConnection(e)) throw e;
      return connect(address);
    }
  }

  private static boolean interruptedConnection(IOException error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause())
      if (cause instanceof EOFException || cause instanceof SocketException
          || cause instanceof SocketTimeoutException) return true;
    return false;
  }

  static String failureDetail(Exception error, boolean downloading) {
    if (error instanceof UnknownHostException)
      return "Нет связи с GitHub. Проверьте подключение к интернету.";
    if (error instanceof SSLException || (error instanceof IOException io && interruptedConnection(io)))
      return "Соединение с GitHub прервалось. Попробуйте позже или с другой сети.";
    if (downloading && error instanceof IOException && error.getMessage() != null)
      return error.getMessage();
    return "Попробуйте ещё раз.";
  }

  private static HttpURLConnection connect(String address) throws IOException {
    URL url = new URL(address);
    for (int redirects = 0; redirects <= 5; redirects++) {
      if (!"https".equals(url.getProtocol()) || !HOSTS.contains(url.getHost())
          || url.getUserInfo() != null || (url.getPort() != -1 && url.getPort() != 443))
        throw new IOException("Недопустимый адрес обновления");
      HttpURLConnection connection = (HttpURLConnection) url.openConnection();
      connection.setInstanceFollowRedirects(false);
      connection.setConnectTimeout(12_000);
      connection.setReadTimeout(20_000);
      connection.setRequestProperty("User-Agent", "Mimohodom-Android");
      try {
        int status = connection.getResponseCode();
        if (status == 200) return connection;
        String redirect = connection.getHeaderField("Location");
        if (status < 300 || status >= 400 || redirect == null)
          throw new IOException("GitHub ответил кодом " + status);
        url = new URL(url, redirect);
      } catch (IOException | RuntimeException e) {
        connection.disconnect();
        throw e;
      }
      connection.disconnect();
    }
    throw new IOException("Слишком много перенаправлений");
  }

  private static String read(String url, int limit) throws IOException {
    HttpURLConnection connection = open(url);
    try (InputStream input = connection.getInputStream()) {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      for (int count; (count = input.read(buffer)) != -1; ) {
        if (bytes.size() + count > limit) throw new IOException("Ответ GitHub слишком большой");
        bytes.write(buffer, 0, count);
      }
      return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    } finally {
      connection.disconnect();
    }
  }

  static File download(Context context, AppUpdateManifest update) throws Exception {
    return download(context, update, (stage, downloaded) -> {});
  }

  static File download(Context context, AppUpdateManifest update, DownloadProgress progress)
      throws Exception {
    File directory = new File(context.getCacheDir(), "updates");
    if (!directory.mkdirs() && !directory.isDirectory())
      throw new IOException("Не удалось подготовить папку для обновления");
    File apk = new File(directory, update.apkName());
    if (matchesCachedApk(apk, update, progress)) {
      verify(context, apk, update);
      return apk;
    }
    progress.update(DownloadStage.CONNECTING, 0);
    try {
      return download(context, update, apk, progress);
    } catch (IOException e) {
      if (!interruptedConnection(e)) throw e;
      progress.update(DownloadStage.RETRYING, 0);
      return download(context, update, apk, progress);
    }
  }

  private static boolean matchesCachedApk(
      File apk, AppUpdateManifest update, DownloadProgress progress) throws Exception {
    if (!apk.isFile() || apk.length() != update.size()) return false;
    progress.update(DownloadStage.VERIFYING, update.size());
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    try (InputStream input = new java.io.FileInputStream(apk)) {
      byte[] buffer = new byte[32 * 1024];
      for (int count; (count = input.read(buffer)) != -1; )
        digest.update(buffer, 0, count);
    } catch (IOException e) {
      return false;
    }
    return hex(digest.digest()).equals(update.sha256());
  }

  private static File download(
      Context context, AppUpdateManifest update, File apk, DownloadProgress progress) throws Exception {
    // Android expects the .apk extension when reading the archive. Only the final path is shared.
    File partial = File.createTempFile("update-", ".apk", context.getCacheDir());
    try {
      HttpURLConnection connection = open(asset(update.tag(), update.apkName()));
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      long size = 0;
      try (InputStream input = connection.getInputStream();
          FileOutputStream output = new FileOutputStream(partial)) {
        progress.update(DownloadStage.DOWNLOADING, 0);
        long lastReport = android.os.SystemClock.elapsedRealtime();
        byte[] buffer = new byte[32 * 1024];
        for (int count; (count = input.read(buffer)) != -1; ) {
          size += count;
          if (size > update.size()) throw new IOException("Размер APK не совпадает с выпуском");
          digest.update(buffer, 0, count);
          output.write(buffer, 0, count);
          long now = android.os.SystemClock.elapsedRealtime();
          if (now - lastReport >= 150 || size == update.size()) {
            progress.update(DownloadStage.DOWNLOADING, size);
            lastReport = now;
          }
        }
      } finally {
        connection.disconnect();
      }
      if (size < update.size()) throw new EOFException("Соединение оборвалось при загрузке APK");
      progress.update(DownloadStage.VERIFYING, size);
      if (!hex(digest.digest()).equals(update.sha256()))
        throw new IOException("Контрольная сумма APK не совпадает с выпуском");
      verify(context, partial, update);
      Files.move(partial.toPath(), apk.toPath(), StandardCopyOption.REPLACE_EXISTING);
      return apk;
    } finally {
      Files.deleteIfExists(partial.toPath());
    }
  }

  @SuppressWarnings("deprecation")
  static long versionCode(PackageInfo info) {
    return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
  }

  @SuppressWarnings("deprecation")
  static void verify(Context context, File apk, AppUpdateManifest update) throws Exception {
    PackageManager packages = context.getPackageManager();
    int flags = Build.VERSION.SDK_INT >= 28
        ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
    PackageInfo installed = packages.getPackageInfo(context.getPackageName(), flags);
    PackageInfo archive = packages.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
    if (archive == null || !installed.packageName.equals(archive.packageName)
        || versionCode(archive) != update.versionCode() || versionCode(archive) <= versionCode(installed)
        || !update.versionName().equals(archive.versionName))
      throw new IOException("APK не подходит для этой версии Мимоходом");
    Set<Signature> signer = signatures(installed);
    if (signer.isEmpty() || !signer.equals(signatures(archive)))
      throw new IOException("Подпись APK отличается от подписи установленного приложения");
  }

  @SuppressWarnings("deprecation")
  private static Set<Signature> signatures(PackageInfo info) {
    Signature[] values = Build.VERSION.SDK_INT >= 28
        ? info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners()
        : info.signatures;
    return values == null ? Collections.emptySet() : new HashSet<>(Arrays.asList(values));
  }

  private static String hex(byte[] bytes) {
    StringBuilder hex = new StringBuilder(bytes.length * 2);
    for (byte b : bytes)
      hex.append(Character.forDigit((b & 0xff) >>> 4, 16)).append(Character.forDigit(b & 15, 16));
    return hex.toString();
  }
}
