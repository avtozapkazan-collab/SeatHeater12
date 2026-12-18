package com.changan.seatheater;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import dalvik.system.PathClassLoader;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class ChanganCanHelper {
    private static final String TAG = "ChanganCanHelper";
    public static final int PROP_SEAT_HEAT = 356517131;
    public static final int ZONE_DRIVER = 1;
    public static final int ZONE_PASSENGER = 4;
    public static final int SENSOR_ENV_TEMP = 291504901;

    private Object carInstance;
    private Object hvacManager;
    private Object propertyManager;
    private Object sensorManager;
    private boolean isConnected = false;
    private boolean bindCompleted = false;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Runnable connectTimeoutRunnable;
    private final StringBuilder diagLog = new StringBuilder();
    private OnStatusListener listener;
    private OnDiagnosticsListener diagnosticsListener;

    public interface OnStatusListener {
        void onConnectionChanged(boolean connected, float ambientTemp);
    }

    public interface OnDiagnosticsListener {
        void onDiagnosticsUpdated(String diagnosticsText);
    }

    public void setDiagnosticsListener(OnDiagnosticsListener diagnosticsListener) {
        this.diagnosticsListener = diagnosticsListener;
    }

    public String getDiagnosticsText() {
        return diagLog.toString();
    }

    private void logDiag(String line) {
        Log.d(TAG, line);
        diagLog.append(line).append("\n");
        if (diagnosticsListener != null) {
            diagnosticsListener.onDiagnosticsUpdated(diagLog.toString());
        }
    }

    private String describeThrowable(Throwable t) {
        Throwable root = (t instanceof InvocationTargetException && t.getCause() != null)
                ? t.getCause()
                : t;
        String msg = root.getMessage();
        return root.getClass().getSimpleName() + (msg != null && !msg.isEmpty() ? ": " + msg : "");
    }

    private Class<?> loadCarClass(Context context) throws ClassNotFoundException {
        try {
            Class<?> cls = Class.forName("android.car.Car");
            logDiag("Car class: загружен стандартно (bootclasspath)");
            return cls;
        } catch (ClassNotFoundException firstErr) {
            File jarFile = new File("/system/framework/android.car.jar");
            if (jarFile.exists()) {
                try {
                    PathClassLoader loader = new PathClassLoader(
                            jarFile.getAbsolutePath(),
                            context.getClassLoader()
                    );
                    Class<?> cls = Class.forName("android.car.Car", true, loader);
                    logDiag("Car class: загружен из /system/framework/android.car.jar");
                    return cls;
                } catch (Throwable jarErr) {
                    logDiag("Car JAR err: " + describeThrowable(jarErr));
                }
            } else {
                logDiag("Файл /system/framework/android.car.jar не найден");
            }
            throw firstErr;
        }
    }

    private void appendEnvironmentInfo(Context context) {
        logDiag("=== SEAT HEATER CAN DIAGNOSTICS (v1.1) ===");
        logDiag("Устройство: " + Build.MANUFACTURER + " " + Build.MODEL
                + " / board=" + Build.BOARD + " / product=" + Build.PRODUCT
                + " / display=" + Build.DISPLAY
                + " (Android " + Build.VERSION.RELEASE + ", SDK " + Build.VERSION.SDK_INT + ")");

        PackageManager pm = context.getPackageManager();
        String pkg = context.getPackageName();
        int climatePerm = pm.checkPermission("android.car.permission.CONTROL_CAR_CLIMATE", pkg);
        int envPerm = pm.checkPermission("android.car.permission.CAR_EXTERIOR_ENVIRONMENT", pkg);
        int writePerm = pm.checkPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE, pkg);
        logDiag("Права -> CONTROL_CAR_CLIMATE=" + (climatePerm == PackageManager.PERMISSION_GRANTED ? "GRANTED" : "DENIED")
                + ", ENV=" + (envPerm == PackageManager.PERMISSION_GRANTED ? "GRANTED" : "DENIED")
                + ", STORAGE=" + (writePerm == PackageManager.PERMISSION_GRANTED ? "GRANTED" : "DENIED"));

        appendBinderServices();
        appendVehiclePackages(pm);
        appendCarSettings(context);
        appendStorageMounts();
    }

    private void appendCarSettings(Context context) {
        List<String> hits = new ArrayList<>();
        scanSettingsUri(context, Settings.System.CONTENT_URI, "sys", hits);
        scanSettingsUri(context, Settings.Global.CONTENT_URI, "glb", hits);
        if (!hits.isEmpty()) {
            int limit = Math.min(hits.size(), 25);
            logDiag("Settings авто-ключи (" + hits.size() + "): " + joinStrings(hits.subList(0, limit), " | "));
        } else {
            logDiag("Settings авто-ключи: совпадений нет");
        }
    }

    private void scanSettingsUri(Context context, Uri uri, String prefix, List<String> hits) {
        try (Cursor c = context.getContentResolver().query(uri, new String[]{"name", "value"}, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                String k = c.getString(0);
                String v = c.getString(1);
                if (k == null) continue;
                String low = k.toLowerCase();
                if (low.contains("seat") || low.contains("heat") || low.contains("warm")
                        || low.contains("hvac") || low.contains("climate") || low.contains("air")
                        || low.contains("car") || low.contains("can") || low.contains("changan")
                        || low.contains("cd569") || low.contains("mcu")) {
                    hits.add(prefix + ":" + k + "=" + v);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void appendBinderServices() {
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            Method listServices = smClass.getMethod("listServices");
            String[] services = (String[]) listServices.invoke(null);
            if (services != null) {
                List<String> relevant = new ArrayList<>();
                for (String s : services) {
                    if (s == null) continue;
                    String low = s.toLowerCase();
                    if (low.contains("car")
                            || low.contains("can")
                            || low.contains("hvac")
                            || low.contains("mcu")
                            || low.contains("changan")
                            || low.contains("incall")
                            || low.contains("vehicle")
                            || low.contains("seat")
                            || low.contains("climate")
                            || low.contains("air")) {
                        relevant.add(s);
                    }
                }
                Collections.sort(relevant);
                logDiag("Binder сервисы (" + services.length + " всего, авто=" + relevant.size() + "): "
                        + (relevant.isEmpty() ? "совпадений нет" : joinStrings(relevant, ", ")));
            }
        } catch (Throwable e) {
            logDiag("ServiceManager.listServices err: " + describeThrowable(e));
        }
    }

    private void appendVehiclePackages(PackageManager pm) {
        try {
            List<PackageInfo> packages = pm.getInstalledPackages(PackageManager.GET_SERVICES);
            List<String> relevantPkgs = new ArrayList<>();
            List<String> relevantServices = new ArrayList<>();
            for (PackageInfo pi : packages) {
                String name = pi.packageName.toLowerCase();
                String ver = pi.versionName != null ? pi.versionName.toLowerCase() : "";
                if (name.contains("changan")
                        || name.contains("cd569")
                        || ver.contains("cd569")
                        || name.contains("incall")
                        || name.contains("hvac")
                        || name.contains("canbus")
                        || name.contains("vehicle")
                        || name.contains("climate")
                        || name.contains("seat")
                        || name.contains("mcu")
                        || name.contains("tbox")
                        || name.contains("wt.")
                        || name.contains("neusoft")
                        || name.equals("android.car")
                        || name.contains(".car")) {
                    relevantPkgs.add(pi.packageName + (pi.versionName != null ? " (" + pi.versionName + ")" : ""));
                    if (pi.services != null) {
                        for (ServiceInfo si : pi.services) {
                            relevantServices.add(pi.packageName + "/" + si.name + " (exported=" + si.exported + ")");
                        }
                    }
                }
            }
            Collections.sort(relevantPkgs);
            logDiag("Авто-пакеты (" + relevantPkgs.size() + "): "
                    + (relevantPkgs.isEmpty() ? "нет" : joinStrings(relevantPkgs, ", ")));
            if (!relevantServices.isEmpty()) {
                int limit = Math.min(relevantServices.size(), 15);
                logDiag("Сервисы авто-пакетов: " + joinStrings(relevantServices.subList(0, limit), " | "));
            }
        } catch (Throwable e) {
            logDiag("PackageManager err: " + describeThrowable(e));
        }
    }

    private void appendStorageMounts() {
        StringBuilder sb = new StringBuilder();
        String[] roots = {"/storage", "/mnt"};
        for (String rootPath : roots) {
            File dir = new File(rootPath);
            if (!dir.exists() || !dir.isDirectory()) continue;
            File[] children = dir.listFiles();
            if (children == null) continue;
            for (File child : children) {
                sb.append(child.getAbsolutePath())
                        .append("[r=").append(child.canRead())
                        .append(",w=").append(child.canWrite())
                        .append("]; ");
            }
        }
        logDiag("Точки монтирования: " + (sb.length() == 0 ? "не найдены" : sb.toString()));
    }

    private String joinStrings(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    public void connect(Context context, OnStatusListener statusListener) {
        this.listener = statusListener;
        this.bindCompleted = false;
        diagLog.setLength(0);
        appendEnvironmentInfo(context);

        try {
            final Class<?> carClass = loadCarClass(context);
            final Context appContext = context.getApplicationContext();

            try {
                Method createCarWithConn = carClass.getMethod("createCar", Context.class, ServiceConnection.class);
                carInstance = createCarWithConn.invoke(null, appContext, new ServiceConnection() {
                    @Override
                    public void onServiceConnected(ComponentName name, IBinder service) {
                        bindCompleted = true;
                        cancelTimeout();
                        try {
                            logDiag("CarService подключен: " + (name != null ? name.flattenToShortString() : "OK"));
                            initManagers(carClass);
                        } catch (Throwable t) {
                            logDiag("Ошибка в onServiceConnected: " + describeThrowable(t));
                            isConnected = false;
                            if (listener != null) listener.onConnectionChanged(false, Float.NaN);
                        }
                    }

                    @Override
                    public void onServiceDisconnected(ComponentName name) {
                        isConnected = false;
                        logDiag("CarService отключен");
                        if (listener != null) listener.onConnectionChanged(false, Float.NaN);
                    }
                });

                if (carInstance != null) {
                    Method connectMethod = carClass.getMethod("connect");
                    connectMethod.invoke(carInstance);
                    logDiag("Вызван car.connect(), ожидание ответа (таймаут 3 сек)...");

                    connectTimeoutRunnable = () -> {
                        if (!bindCompleted) {
                            logDiag("ТАЙМАУТ: CarService не ответил за 3 сек (в этой прошивке AOSP CarService отсутствует или недоступен для сторонних APK)");
                            trySimpleCreateCar(carClass, appContext);
                        }
                    };
                    mainHandler.postDelayed(connectTimeoutRunnable, 3000L);
                    return;
                }
            } catch (Throwable connErr) {
                logDiag("createCar(ctx, conn) err: " + describeThrowable(connErr));
            }

            trySimpleCreateCar(carClass, appContext);
        } catch (Throwable e) {
            logDiag("Car API недоступен: " + describeThrowable(e));
            isConnected = false;
            if (listener != null) listener.onConnectionChanged(false, Float.NaN);
        }
    }

    private void trySimpleCreateCar(Class<?> carClass, Context appContext) {
        try {
            Method createCarSimple = carClass.getMethod("createCar", Context.class);
            carInstance = createCarSimple.invoke(null, appContext);
            if (carInstance != null) {
                bindCompleted = true;
                logDiag("Car создан через createCar(ctx)");
                initManagers(carClass);
                return;
            }
        } catch (Throwable simpleErr) {
            logDiag("createCar(ctx) err: " + describeThrowable(simpleErr));
        }
        isConnected = false;
        if (listener != null) listener.onConnectionChanged(false, Float.NaN);
    }

    private void cancelTimeout() {
        if (connectTimeoutRunnable != null) {
            mainHandler.removeCallbacks(connectTimeoutRunnable);
            connectTimeoutRunnable = null;
        }
    }

    private void initManagers(Class<?> carClass) {
        try {
            Method getCarManager = carClass.getMethod("getCarManager", String.class);
            hvacManager = safeGetManager(getCarManager, "hvac");
            propertyManager = safeGetManager(getCarManager, "property");
            sensorManager = safeGetManager(getCarManager, "sensor");

            logDiag("Менеджеры -> hvac=" + (hvacManager != null ? "OK" : "null")
                    + ", property=" + (propertyManager != null ? "OK" : "null")
                    + ", sensor=" + (sensorManager != null ? "OK" : "null"));

            isConnected = (hvacManager != null || propertyManager != null);
            float temp = readAmbientTemp();
            if (listener != null) listener.onConnectionChanged(isConnected, temp);
        } catch (Throwable e) {
            logDiag("Ошибка initManagers: " + describeThrowable(e));
            isConnected = false;
            if (listener != null) listener.onConnectionChanged(false, Float.NaN);
        }
    }

    private Object safeGetManager(Method getCarManager, String name) {
        try {
            return getCarManager.invoke(carInstance, name);
        } catch (Throwable e) {
            logDiag("getCarManager("" + name + "") err: " + describeThrowable(e));
            return null;
        }
    }

    public void disconnect() {
        cancelTimeout();
        listener = null;
        diagnosticsListener = null;
        if (carInstance != null) {
            try {
                Method disconnectMethod = carInstance.getClass().getMethod("disconnect");
                disconnectMethod.invoke(carInstance);
            } catch (Exception e) {
                Log.e(TAG, "Disconnect error", e);
            } finally {
                carInstance = null;
                hvacManager = null;
                propertyManager = null;
                sensorManager = null;
                isConnected = false;
            }
        }
    }

    public void setSeatHeat(int zone, int level) {
        if (hvacManager != null) {
            try {
                Method setIntProperty = hvacManager.getClass().getMethod("setIntProperty", int.class, int.class, int.class);
                setIntProperty.invoke(hvacManager, PROP_SEAT_HEAT, zone, level);
                logDiag("hvac.setIntProperty(zone=" + zone + ", lvl=" + level + ") OK");
                return;
            } catch (Throwable e) {
                logDiag("hvac.set err: " + describeThrowable(e));
            }
        }
        if (propertyManager != null) {
            try {
                Method setIntProperty = propertyManager.getClass().getMethod("setIntProperty", int.class, int.class, int.class);
                setIntProperty.invoke(propertyManager, PROP_SEAT_HEAT, zone, level);
                logDiag("property.setIntProperty(zone=" + zone + ", lvl=" + level + ") OK");
                return;
            } catch (Throwable e) {
                logDiag("property.set err: " + describeThrowable(e));
            }
        }
        if (hvacManager == null && propertyManager == null) {
            logDiag("setSeatHeat(zone=" + zone + ", lvl=" + level + "): CAN не подключен");
        }
    }

    public int getSeatHeat(int zone) {
        if (hvacManager != null) {
            try {
                Method getIntProperty = hvacManager.getClass().getMethod("getIntProperty", int.class, int.class);
                Object val = getIntProperty.invoke(hvacManager, PROP_SEAT_HEAT, zone);
                return (val instanceof Integer) ? (Integer) val : 0;
            } catch (Throwable e) {
                logDiag("hvac.get(zone=" + zone + ") err: " + describeThrowable(e));
            }
        }
        if (propertyManager != null) {
            try {
                Method getIntProperty = propertyManager.getClass().getMethod("getIntProperty", int.class, int.class);
                Object val = getIntProperty.invoke(propertyManager, PROP_SEAT_HEAT, zone);
                return (val instanceof Integer) ? (Integer) val : 0;
            } catch (Throwable e) {
                logDiag("property.get(zone=" + zone + ") err: " + describeThrowable(e));
            }
        }
        return 0;
    }

    public float readAmbientTemp() {
        if (sensorManager != null) {
            try {
                Method getLatestSensorEvent = sensorManager.getClass().getMethod("getLatestSensorEvent", int.class);
                Object event = getLatestSensorEvent.invoke(sensorManager, SENSOR_ENV_TEMP);
                if (event != null) {
                    float[] floatValues = (float[]) event.getClass().getField("floatValues").get(event);
                    if (floatValues != null && floatValues.length > 0) {
                        return floatValues[0];
                    }
                }
            } catch (Throwable e) {
                logDiag("sensor.temp err: " + describeThrowable(e));
            }
        }
        if (propertyManager != null) {
            try {
                Method getFloatProperty = propertyManager.getClass().getMethod("getFloatProperty", int.class, int.class);
                Object val = getFloatProperty.invoke(propertyManager, SENSOR_ENV_TEMP, 0);
                if (val instanceof Float) {
                    return (Float) val;
                }
            } catch (Throwable e) {
                logDiag("property.temp err: " + describeThrowable(e));
            }
        }
        return Float.NaN;
    }
}
