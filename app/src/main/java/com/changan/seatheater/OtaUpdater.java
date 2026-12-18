package com.changan.seatheater;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class OtaUpdater {
    public static final String DEFAULT_OTA_URL = "https://mbeast.ru";
    private static final String PREF_OTA_SITE_URL = "ota_site_url";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private OtaUpdater() {
    }

    public static String getBaseDefaultUrl() {
        String builtIn = BuildConfig.OTA_URL != null ? BuildConfig.OTA_URL.trim() : "";
        return builtIn.isEmpty() ? DEFAULT_OTA_URL : builtIn;
    }

    public static String getManifestUrl(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("seat_prefs", Context.MODE_PRIVATE);
        String saved = prefs.getString(PREF_OTA_SITE_URL, "");
        if (saved != null && !saved.trim().isEmpty()) {
            return normalizeManifestUrl(saved);
        }
        return normalizeManifestUrl(getBaseDefaultUrl());
    }

    public static void saveManifestUrl(Context context, String rawUrl) {
        String normalized = normalizeManifestUrl(rawUrl);
        SharedPreferences.Editor editor = context.getSharedPreferences("seat_prefs", Context.MODE_PRIVATE).edit();
        if (normalized.isEmpty()) {
            editor.remove(PREF_OTA_SITE_URL);
        } else {
            editor.putString(PREF_OTA_SITE_URL, normalized);
        }
        editor.apply();
    }

    public static String formatButtonLabel(Context context) {
        String url = getManifestUrl(context);
        if (url.isEmpty()) {
            return "ОБНОВЛЕНИЕ С САЙТА (v" + BuildConfig.VERSION_NAME + " · задать URL)";
        }
        return "ПРОВЕРИТЬ ОБНОВЛЕНИЕ С САЙТА (v" + BuildConfig.VERSION_NAME + ")";
    }

    public static void showSiteUrlDialog(Activity activity, Runnable onSaved) {
        EditText input = new EditText(activity);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setHint(DEFAULT_OTA_URL);
        String current = getManifestUrl(activity);
        if (!current.isEmpty()) {
            input.setText(current);
            input.setSelection(current.length());
        }

        LinearLayout wrap = new LinearLayout(activity);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(36, 16, 36, 8);
        wrap.addView(input);

        new AlertDialog.Builder(activity)
                .setTitle("Сайт обновлений (OTA)")
                .setMessage("По умолчанию используется " + DEFAULT_OTA_URL + ". "
                        + "Для теста можно указать другой адрес или прямую ссылку на version.json:")
                .setView(wrap)
                .setPositiveButton("Сохранить", (d, w) -> {
                    saveManifestUrl(activity, input.getText().toString());
                    if (onSaved != null) onSaved.run();
                    Toast.makeText(
                            activity,
                            "Сайт OTA: " + getManifestUrl(activity),
                            Toast.LENGTH_SHORT
                    ).show();
                })
                .setNeutralButton("По умолчанию", (d, w) -> {
                    saveManifestUrl(activity, "");
                    if (onSaved != null) onSaved.run();
                    Toast.makeText(
                            activity,
                            "Сброшено на " + getManifestUrl(activity),
                            Toast.LENGTH_SHORT
                    ).show();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    public static void checkForUpdate(Activity activity, boolean manual) {
        String manifestUrl = getManifestUrl(activity);
        if (manifestUrl.isEmpty()) {
            if (manual) {
                showSiteUrlDialog(activity, () -> {
                    if (!getManifestUrl(activity).isEmpty()) {
                        checkForUpdate(activity, true);
                    }
                });
            }
            return;
        }

        if (manual) {
            Toast.makeText(activity, "Проверка обновлений (" + manifestUrl + ")...", Toast.LENGTH_SHORT).show();
        }

        IO.execute(() -> {
            try {
                String checkUrl = appendCacheBuster(manifestUrl);
                String jsonRaw = httpGetText(checkUrl);
                JSONObject ver = new JSONObject(jsonRaw);

                int remoteCode = ver.optInt("versionCode", -1);
                String remoteName = ver.optString("versionName", "").trim();
                String notes = ver.optString("changelog",
                        ver.optString("notes",
                                ver.optString("releaseNotes", ""))).trim();
                String apkField = ver.optString("apkUrl",
                        ver.optString("apk",
                                ver.optString("url", ""))).trim();

                if (apkField.isEmpty()) {
                    apkField = "app-debug.apk";
                }
                String resolvedApkUrl = new URL(new URL(manifestUrl), apkField).toString();

                if (remoteCode <= 0 && remoteName.isEmpty()) {
                    if (manual) {
                        MAIN.post(() -> Toast.makeText(
                                activity,
                                "Некорректный version.json на сайте",
                                Toast.LENGTH_LONG
                        ).show());
                    }
                    return;
                }

                boolean hasNewer = remoteCode > 0
                        ? remoteCode > BuildConfig.VERSION_CODE
                        : compareVersionNames(remoteName, BuildConfig.VERSION_NAME) > 0;

                final String showName = remoteName.isEmpty() ? ("#" + remoteCode) : remoteName;
                final int showCode = remoteCode;
                final String finalApkUrl = resolvedApkUrl;
                final String finalNotes = notes;

                if (hasNewer) {
                    MAIN.post(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        StringBuilder msg = new StringBuilder();
                        msg.append("Установлена версия: v").append(BuildConfig.VERSION_NAME)
                                .append(" (код ").append(BuildConfig.VERSION_CODE).append(")\n");
                        msg.append("Новая версия: v").append(showName);
                        if (showCode > 0) {
                            msg.append(" (код ").append(showCode).append(")");
                        }
                        if (!finalNotes.isEmpty()) {
                            msg.append("\n\n").append(finalNotes);
                        }
                        new AlertDialog.Builder(activity)
                                .setTitle("Доступно обновление с сайта")
                                .setMessage(msg.toString())
                                .setPositiveButton("Скачать и установить",
                                        (d, w) -> downloadAndInstall(activity, finalApkUrl, showName))
                                .setNegativeButton("Позже", null)
                                .show();
                    });
                } else if (manual) {
                    MAIN.post(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        Toast.makeText(
                                activity,
                                "На сайте актуальная версия v" + BuildConfig.VERSION_NAME,
                                Toast.LENGTH_SHORT
                        ).show();
                    });
                }
            } catch (Throwable t) {
                if (manual) {
                    String err = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                    MAIN.post(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        Toast.makeText(activity, "Ошибка проверки сайта OTA: " + err, Toast.LENGTH_LONG).show();
                    });
                }
            }
        });
    }

    private static void downloadAndInstall(Activity activity, String apkUrl, String versionLabel) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(
                    activity,
                    "Разрешите установку обновлений для UNI-S Климат и нажмите ещё раз",
                    Toast.LENGTH_LONG
            ).show();
            try {
                Intent permIntent = new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName())
                );
                activity.startActivity(permIntent);
            } catch (Throwable ignored) {
            }
            return;
        }

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(40, 24, 40, 24);

        TextView tvProgress = new TextView(activity);
        tvProgress.setText("Загрузка обновления v" + versionLabel + "...");
        box.addView(tvProgress);

        ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setIndeterminate(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        lp.topMargin = 20;
        box.addView(progressBar, lp);

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("Обновление по воздуху")
                .setView(box)
                .setCancelable(false)
                .create();
        dialog.show();

        IO.execute(() -> {
            HttpURLConnection conn = null;
            try {
                File dir = new File(activity.getCacheDir(), "updates");
                if (!dir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                }
                File outFile = new File(dir, "update.apk");
                if (outFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    outFile.delete();
                }

                conn = openFollowingRedirects(appendCacheBuster(apkUrl), false);
                int total = conn.getContentLength();
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(outFile)) {
                    byte[] buf = new byte[16384];
                    long downloaded = 0;
                    int lastPct = -1;
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        downloaded += n;
                        if (total > 0) {
                            int pct = (int) Math.min(100, (downloaded * 100L) / total);
                            if (pct != lastPct) {
                                lastPct = pct;
                                final int showPct = pct;
                                MAIN.post(() -> {
                                    progressBar.setIndeterminate(false);
                                    progressBar.setProgress(showPct);
                                    tvProgress.setText("Загрузка v" + versionLabel + ": " + showPct + "%");
                                });
                            }
                        }
                    }
                    out.flush();
                }

                MAIN.post(() -> {
                    if (dialog.isShowing()) dialog.dismiss();
                    launchApkInstaller(activity, outFile);
                });
            } catch (Throwable t) {
                String err = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                MAIN.post(() -> {
                    if (dialog.isShowing()) dialog.dismiss();
                    Toast.makeText(activity, "Не удалось скачать обновление: " + err, Toast.LENGTH_LONG).show();
                });
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    private static void launchApkInstaller(Activity activity, File apkFile) {
        try {
            Uri uri = FileProvider.getUriForFile(
                    activity,
                    activity.getPackageName() + ".fileprovider",
                    apkFile
            );
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(uri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(install);
        } catch (Throwable t) {
            Toast.makeText(
                    activity,
                    "Ошибка запуска установщика: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()),
                    Toast.LENGTH_LONG
            ).show();
        }
    }

    private static String httpGetText(String urlStr) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = openFollowingRedirects(urlStr, true);
            int code = conn.getResponseCode();
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            StringBuilder sb = new StringBuilder();
            if (stream != null) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line).append('\n');
                    }
                }
            }
            if (code >= 400) {
                throw new IllegalStateException("HTTP " + code);
            }
            return sb.toString();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static HttpURLConnection openFollowingRedirects(String urlStr, boolean isJson) throws Exception {
        String current = urlStr;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent", "UniS-Climate-OTA");
            conn.setRequestProperty("Cache-Control", "no-cache");
            conn.setRequestProperty("Pragma", "no-cache");
            if (isJson) {
                conn.setRequestProperty("Accept", "application/json");
            }
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IllegalStateException("Empty redirect");
                }
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            return conn;
        }
        throw new IllegalStateException("Too many redirects");
    }

    private static String appendCacheBuster(String url) {
        String sep = url.contains("?") ? "&" : "?";
        return url + sep + "_ts=" + System.currentTimeMillis();
    }

    private static int compareVersionNames(String a, String b) {
        String[] pa = a.replaceAll("[^0-9.]", "").split("\\.");
        String[] pb = b.replaceAll("[^0-9.]", "").split("\\.");
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int va = i < pa.length && !pa[i].isEmpty() ? parseSafe(pa[i]) : 0;
            int vb = i < pb.length && !pb[i].isEmpty() ? parseSafe(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static int parseSafe(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String normalizeManifestUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            s = "https://" + s;
        }
        int schemeIdx = s.indexOf("://");
        int pathStart = s.indexOf('/', schemeIdx + 3);
        if (pathStart < 0) {
            return s + "/version.json";
        }
        if (s.endsWith("/")) {
            return s + "version.json";
        }
        String path = s.substring(pathStart);
        if (!path.toLowerCase(Locale.ROOT).endsWith(".json")) {
            return s + "/version.json";
        }
        return s;
    }
}
