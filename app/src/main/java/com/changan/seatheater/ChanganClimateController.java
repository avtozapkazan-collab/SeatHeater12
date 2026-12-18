package com.changan.seatheater;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ChanganClimateController {
    private static final String TAG = "ChanganClimateCtrl";
    private static final int STATUS_AVAILABLE = 0;

    public interface Listener {
        void onClimateStateChanged(ClimateState state);
    }

    private static volatile ChanganClimateController instance;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final Set<Listener> listeners = new CopyOnWriteArraySet<>();
    private final Object lock = new Object();

    private final ClimateState state = new ClimateState();
    private int retainCount = 0;

    private Object carObj;

    // 1. CarHvacManager ("hvac") — основной канал, как в рабочем Seatheat.apk
    private Object hvacManagerObj;
    private Object hvacCallbackProxy;
    private Method mHvacRegisterCallback;
    private Method mHvacUnregisterCallback;
    private Method mHvacGetPropertyList;
    private Method mHvacGetInt;
    private Method mHvacGetFloat;
    private Method mHvacGetBoolean;
    private Method mHvacSetInt;
    private Method mHvacSetFloat;
    private Method mHvacSetBoolean;

    // 2. CarVendorExtensionManager ("vendor_extension")
    private Object vendorManagerObj;
    private Object vendorCallbackProxy;
    private Method mVendorRegisterCallback;
    private Method mVendorUnregisterCallback;
    private Method mVendorGetProperties;

    // 3. CarSensorManager ("sensor")
    private Object sensorManagerObj;
    private Object sensorListenerProxy;
    private Method mSensorRegisterListener;
    private Method mSensorUnregisterListener;
    private Method mSensorGetLatestEvent;
    private Field fSensorType;
    private Field fSensorFloatValues;
    private Field fSensorIntValues;

    // 4. CarPropertyManager ("property") — резервный канал, если CarHvacManager не подключился
    private Object propertyManagerObj;
    private Object propertyCallbackProxy;
    private Method mPropRegisterCallback;
    private Method mPropUnregisterCallback;
    private Method mPropGetPropertyList;
    private Method mPropGetProperty;
    private Method mPropSetIntProperty;
    private Method mPropSetFloatProperty;
    private Method mPropSetBooleanProperty;

    private boolean callbacksRegistered = false;
    private boolean extraSensorsRegistered = false;
    private int singleZoneTempArea = ChanganVehicleProperties.AREA_DRIVER;
    private Float maxAcPrevTemp = null;
    private int maxAcPrevFan = 2;
    private int maxAcPrevDir = ChanganVehicleProperties.FAN_DIR_FACE;
    private boolean maxAcPrevAc = false;
    private boolean maxAcPrevRecirc = false;
    private boolean maxAcCompositeApplied = false;
    private int fanAdjustGeneration = 0;
    private long tempAdjustLockUntilMs = 0L;

    // Датчик присутствия переднего пассажира (557855997 или альтернативный HAL-датчик): срабатывание 1 раз за поездку
    private static final long PASSENGER_OCCUPANCY_HOLD_MS = 3500L;
    public static final String PREF_ALT_OCC_PROP_ID = "alt_occ_prop_id";
    public static final String PREF_ALT_OCC_AREA_ID = "alt_occ_area_id";
    public static final String PREF_ALT_OCC_TRIGGER_VAL = "alt_occ_trigger_val";

    private long occupancyOneSinceMs = 0L;
    private boolean passengerAutoHeatDoneThisTrip = false;
    private String diagPassengerSensor = "ожидание опроса...";
    private volatile int customOccPropId = 0;
    private volatile int customOccAreaId = 0;
    private volatile int customOccTriggerVal = 1;
    private final Runnable passengerAutoHeatCheckRunnable = this::verifyPassengerOccupancyAutoHeat;

    // Сырые значения датчиков вольтажа сети (557845122 основной, 557903971 резервный)
    private Integer lastRawBattPrimary = null;
    private Integer lastRawBattBackup = null;
    private String diagBattPrimary = "нет";
    private String diagBattBackup = "нет";

    // Подтверждённые AreaId из CarPropertyConfig
    private volatile int windshieldHeatArea = ChanganVehicleProperties.AREA_VEHICLE_GLOBAL;
    private volatile int[] battPrimaryAreas = new int[0];
    private volatile int[] battBackupAreas = new int[0];
    private volatile int[] passengerOccAreas = new int[0];
    private volatile int[] buckleAreas = new int[0];
    private volatile boolean propManagerConfigInspected = false;
    private volatile boolean passengerOccInHalConfig = false;
    private int windshieldWriteGen = 0;
    private int rearLeftWriteGen = 0;
    private int rearRightWriteGen = 0;

    // Кэш reflection-методов android.car.Car и CarPropertyValue
    private Method mCarConnect;
    private Method mCarDisconnect;
    private Method mCarIsConnected;
    private Method mCarGetCarManager;

    private Method mValGetPropId;
    private Method mValGetAreaId;
    private Method mValGetStatus;
    private Method mValGetValue;

    public static final class HalPropertySnapshot {
        public final int propId;
        public final int areaId;
        public final int status;
        public final String valueStr;
        public final Integer intVal;

        public HalPropertySnapshot(int propId, int areaId, int status, String valueStr, Integer intVal) {
            this.propId = propId;
            this.areaId = areaId;
            this.status = status;
            this.valueStr = valueStr;
            this.intVal = intVal;
        }

        public String key() {
            return propId + ":" + areaId;
        }
    }

    public interface SnapshotCallback {
        void onSnapshotReady(List<HalPropertySnapshot> entries, String error);
    }

    private ChanganClimateController(Context context) {
        this.appContext = context.getApplicationContext();
        loadCustomOccPrefs();
    }

    private void loadCustomOccPrefs() {
        SharedPreferences prefs = appContext.getSharedPreferences("seat_prefs", Context.MODE_PRIVATE);
        customOccPropId = prefs.getInt(PREF_ALT_OCC_PROP_ID, 0);
        customOccAreaId = prefs.getInt(PREF_ALT_OCC_AREA_ID, 0);
        customOccTriggerVal = prefs.getInt(PREF_ALT_OCC_TRIGGER_VAL, 1);
    }

    public void setCustomPassengerSensor(int propId, int areaId, int triggerVal) {
        SharedPreferences prefs = appContext.getSharedPreferences("seat_prefs", Context.MODE_PRIVATE);
        prefs.edit()
                .putInt(PREF_ALT_OCC_PROP_ID, propId)
                .putInt(PREF_ALT_OCC_AREA_ID, areaId)
                .putInt(PREF_ALT_OCC_TRIGGER_VAL, triggerVal)
                .apply();
        synchronized (lock) {
            customOccPropId = propId;
            customOccAreaId = areaId;
            customOccTriggerVal = triggerVal;
            state.frontPassengerOccupancy = null;
            state.passengerTriggerMatched = false;
            occupancyOneSinceMs = 0L;
            passengerAutoHeatDoneThisTrip = false;
            state.passengerAutoHeatTriggered = false;
            diagPassengerSensor = "переключение датчика...";
        }
        mainHandler.removeCallbacks(passengerAutoHeatCheckRunnable);
        ioExecutor.execute(() -> {
            Object propMgr;
            synchronized (lock) {
                propMgr = propertyManagerObj;
            }
            if (propMgr != null && mPropRegisterCallback != null && propertyCallbackProxy != null && propId != 0) {
                try {
                    invokeUnwrapped(mPropRegisterCallback, propMgr, propertyCallbackProxy, propId, 0.0f);
                } catch (Throwable ignored) {
                }
            }
            if (propMgr != null) {
                readExtraSensorsFromPropertyManager(propMgr);
            }
            synchronized (lock) {
                evaluatePassengerOccupancyLocked();
            }
            notifyAllListeners();
        });
    }

    public boolean isCustomPassengerSensorActive() {
        return customOccPropId != 0;
    }

    public int getCustomOccPropId() {
        return customOccPropId;
    }

    public int getCustomOccAreaId() {
        return customOccAreaId;
    }

    public int getCustomOccTriggerVal() {
        return customOccTriggerVal;
    }

    public static ChanganClimateController getInstance(Context context) {
        if (instance == null) {
            synchronized (ChanganClimateController.class) {
                if (instance == null) {
                    instance = new ChanganClimateController(context);
                }
            }
        }
        return instance;
    }

    public ClimateState getCurrentState() {
        synchronized (lock) {
            return state.copy();
        }
    }

    public void retain(Listener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
        boolean shouldConnect;
        synchronized (lock) {
            retainCount++;
            shouldConnect = (retainCount == 1) || (carObj == null);
        }
        if (shouldConnect) {
            connect();
        } else {
            notifyListener(listener);
        }
    }

    public void release(Listener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
        boolean shouldDisconnect;
        synchronized (lock) {
            if (retainCount > 0) retainCount--;
            shouldDisconnect = (retainCount == 0);
        }
        if (shouldDisconnect) {
            disconnect();
        }
    }

    private final ServiceConnection carConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            ioExecutor.execute(() -> {
                Object currentCar;
                synchronized (lock) {
                    currentCar = carObj;
                }
                if (currentCar == null || mCarGetCarManager == null) return;

                try {
                    initCarPropertyValueReflection();
                } catch (Throwable t) {
                    Log.e(TAG, "CarPropertyValue reflection error", t);
                    updateConnection(
                            ClimateState.ConnectionStatus.UNAVAILABLE,
                            "Ошибка android.car.hardware.CarPropertyValue",
                            safeMsg(unwrapCause(t))
                    );
                    return;
                }

                String hvacError = null;
                boolean hvacConnected = false;
                boolean hvacCallbackOk = false;

                // 1) Основной канал: CarHvacManager ("hvac") — изолированный try/catch
                try {
                    Object hvacMgr = invokeUnwrapped(mCarGetCarManager, currentCar, "hvac");
                    if (hvacMgr != null) {
                        initHvacManagerReflection(hvacMgr);
                        synchronized (lock) {
                            hvacManagerObj = hvacMgr;
                        }
                        if (hvacCallbackProxy != null && mHvacRegisterCallback != null) {
                            try {
                                invokeUnwrapped(mHvacRegisterCallback, hvacMgr, hvacCallbackProxy);
                                hvacCallbackOk = true;
                            } catch (Throwable cbErr) {
                                Log.w(TAG, "CarHvac registerCallback failed: " + safeMsg(unwrapCause(cbErr)));
                            }
                        }
                        int hvacProps = detectHvacProperties(hvacMgr);
                        hvacConnected = true;
                        synchronized (lock) {
                            callbacksRegistered = hvacCallbackOk;
                            state.connectionStatus = ClimateState.ConnectionStatus.CONNECTED;
                            state.statusMessage = "CarHvacManager подключён";
                            state.lastEventLog = "CarHvacManager: свойств " + hvacProps
                                    + (hvacCallbackOk ? " (live-подписка)" : " (live-опрос)");
                        }
                        notifyAllListeners();
                    }
                } catch (Throwable t) {
                    Throwable cause = unwrapCause(t);
                    hvacError = safeMsg(cause);
                    Log.w(TAG, "CarHvacManager init failed: " + hvacError, cause);
                    synchronized (lock) {
                        hvacManagerObj = null;
                    }
                }

                // 2) Канал внешних датчиков: CarSensorManager ("sensor") — изолированный try/catch
                try {
                    Object sensorMgr = invokeUnwrapped(mCarGetCarManager, currentCar, "sensor");
                    if (sensorMgr != null) {
                        initSensorManagerReflection(sensorMgr);
                        synchronized (lock) {
                            sensorManagerObj = sensorMgr;
                        }
                        registerOutsideTempSensor(sensorMgr);
                    }
                } catch (Throwable t) {
                    Log.d(TAG, "CarSensorManager skip: " + safeMsg(unwrapCause(t)));
                }

                // 3) Канал расширений Changan: CarVendorExtensionManager ("vendor_extension") — изолированный try/catch
                try {
                    Object vendorMgr = invokeUnwrapped(mCarGetCarManager, currentCar, "vendor_extension");
                    if (vendorMgr != null) {
                        initVendorManagerReflection(vendorMgr);
                        synchronized (lock) {
                            vendorManagerObj = vendorMgr;
                        }
                        if (vendorCallbackProxy != null && mVendorRegisterCallback != null) {
                            invokeUnwrapped(mVendorRegisterCallback, vendorMgr, vendorCallbackProxy);
                        }
                    }
                } catch (Throwable t) {
                    Log.d(TAG, "CarVendorExtensionManager skip: " + safeMsg(unwrapCause(t)));
                }

                // 4) CarPropertyManager ("property"): основной при отказе hvac или резервный канал для свойств 0x2140xxxx
                try {
                    Object propMgr = invokeUnwrapped(mCarGetCarManager, currentCar, "property");
                    if (propMgr != null) {
                        initPropertyManagerReflection(propMgr);
                        synchronized (lock) {
                            propertyManagerObj = propMgr;
                            if (!hvacConnected) {
                                state.connectionStatus = ClimateState.ConnectionStatus.CONNECTED;
                                state.statusMessage = "CarPropertyManager подключён";
                                state.lastEventLog = "Подписка на свойства Changan HVAC...";
                            }
                        }
                        detectTempAreaIdFromPropertyManager(propMgr);
                        if (!hvacConnected) {
                            notifyAllListeners();
                            registerAllPropertyCallbacks(propMgr);
                        } else if (!hvacCallbackOk) {
                            registerAllPropertyCallbacks(propMgr);
                        } else {
                            registerExtraSensorCallbacks(propMgr);
                        }
                    }
                } catch (Throwable t) {
                    if (!hvacConnected) {
                        Throwable cause = unwrapCause(t);
                        if (cause instanceof SecurityException) {
                            handleSecurityException("CarHvac + CarPropertyManager", (SecurityException) cause);
                            return;
                        }
                        updateConnection(
                                ClimateState.ConnectionStatus.UNAVAILABLE,
                                "Ошибка CarService: " + safeMsg(cause),
                                (hvacError != null ? "HVAC: " + hvacError + " | " : "") + safeMsg(cause)
                        );
                        return;
                    }
                }

                if (!hvacConnected) {
                    Object propCheck;
                    synchronized (lock) {
                        propCheck = propertyManagerObj;
                    }
                    if (propCheck == null) {
                        if (hvacError != null) {
                            handleSecurityException("CarHvacManager", new SecurityException(hvacError));
                        } else {
                            updateConnection(
                                    ClimateState.ConnectionStatus.UNAVAILABLE,
                                    "CarHvacManager и CarPropertyManager недоступны",
                                    "getCarManager(\"hvac\") вернул null"
                            );
                        }
                        return;
                    }
                }

                // Чтение начальных значений через CarHvacManager + CarSensorManager
                syncAllInitialValues();
            });
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            synchronized (lock) {
                hvacManagerObj = null;
                vendorManagerObj = null;
                sensorManagerObj = null;
                propertyManagerObj = null;
                hvacCallbackProxy = null;
                vendorCallbackProxy = null;
                sensorListenerProxy = null;
                propertyCallbackProxy = null;
                callbacksRegistered = false;
                extraSensorsRegistered = false;
                occupancyOneSinceMs = 0L;
                propManagerConfigInspected = false;
                passengerOccInHalConfig = false;
                passengerOccAreas = new int[0];
                buckleAreas = new int[0];
                diagPassengerSensor = "нет связи с CarService";
                lastRawBattPrimary = null;
                lastRawBattBackup = null;
                diagBattPrimary = "нет";
                diagBattBackup = "нет";
                state.frontPassengerOccupancy = null;
                state.passengerTriggerMatched = false;
                state.passengerSensorDiag = "";
                state.buckleStatuses = new int[]{-1, -1, -1, -1, -1};
                state.boardVoltage = null;
                state.boardVoltageRaw = null;
                state.boardVoltageSource = "";
                state.boardVoltageDiag = "";
                state.connectionStatus = ClimateState.ConnectionStatus.DISCONNECTED;
                state.statusMessage = "CarService отключён";
            }
            mainHandler.removeCallbacks(passengerAutoHeatCheckRunnable);
            notifyAllListeners();
        }
    };

    private void connect() {
        synchronized (lock) {
            if (carObj != null) {
                return;
            }
            state.connectionStatus = ClimateState.ConnectionStatus.CONNECTING;
            state.statusMessage = "Подключение к CarService...";
        }
        notifyAllListeners();

        ioExecutor.execute(() -> {
            try {
                Class<?> carClass = Class.forName("android.car.Car");
                mCarConnect = carClass.getMethod("connect");
                mCarDisconnect = carClass.getMethod("disconnect");
                mCarIsConnected = carClass.getMethod("isConnected");
                mCarGetCarManager = carClass.getMethod("getCarManager", String.class);

                Method createCarWithConn = carClass.getMethod("createCar", Context.class, ServiceConnection.class);
                Object created = invokeUnwrapped(createCarWithConn, null, appContext, carConnection);
                if (created == null) {
                    updateConnection(
                            ClimateState.ConnectionStatus.UNAVAILABLE,
                            "Car.createCar() недоступен на этом устройстве",
                            "Системный android.car.jar вернул null"
                    );
                    return;
                }
                synchronized (lock) {
                    carObj = created;
                }
                invokeUnwrapped(mCarConnect, created);
            } catch (ClassNotFoundException cnfe) {
                updateConnection(
                        ClimateState.ConnectionStatus.UNAVAILABLE,
                        "Нет системной библиотеки android.car",
                        "Устройство без android.car.jar"
                );
            } catch (Throwable t) {
                Throwable cause = unwrapCause(t);
                if (cause instanceof SecurityException) {
                    handleSecurityException("Car.createCar", (SecurityException) cause);
                } else {
                    Log.e(TAG, "Car connect failed", cause);
                    updateConnection(
                            ClimateState.ConnectionStatus.UNAVAILABLE,
                            "Не удалось подключиться к CarService",
                            safeMsg(cause)
                    );
                }
            }
        });
    }

    private void disconnect() {
        Object hvacMgr;
        Object hvacProxy;
        Method hvacUnreg;

        Object vendorMgr;
        Object vendorProxy;
        Method vendorUnreg;

        Object sensorMgr;
        Object sensorProxy;
        Method sensorUnreg;

        Object propMgr;
        Object propProxy;
        Method propUnreg;

        Object currentCar;
        Method disconn;
        Method isConn;

        synchronized (lock) {
            hvacMgr = hvacManagerObj;
            hvacProxy = hvacCallbackProxy;
            hvacUnreg = mHvacUnregisterCallback;

            vendorMgr = vendorManagerObj;
            vendorProxy = vendorCallbackProxy;
            vendorUnreg = mVendorUnregisterCallback;

            sensorMgr = sensorManagerObj;
            sensorProxy = sensorListenerProxy;
            sensorUnreg = mSensorUnregisterListener;

            propMgr = propertyManagerObj;
            propProxy = propertyCallbackProxy;
            propUnreg = mPropUnregisterCallback;

            currentCar = carObj;
            disconn = mCarDisconnect;
            isConn = mCarIsConnected;

            hvacManagerObj = null;
            vendorManagerObj = null;
            sensorManagerObj = null;
            propertyManagerObj = null;
            hvacCallbackProxy = null;
            vendorCallbackProxy = null;
            sensorListenerProxy = null;
            propertyCallbackProxy = null;
            carObj = null;
            callbacksRegistered = false;
            extraSensorsRegistered = false;
            occupancyOneSinceMs = 0L;
            lastRawBattPrimary = null;
            lastRawBattBackup = null;
            diagBattPrimary = "нет";
            diagBattBackup = "нет";
            state.boardVoltage = null;
            state.boardVoltageRaw = null;
            state.boardVoltageSource = "";
            state.boardVoltageDiag = "";
            state.connectionStatus = ClimateState.ConnectionStatus.DISCONNECTED;
            state.statusMessage = "CarService отключён";
        }
        mainHandler.removeCallbacks(passengerAutoHeatCheckRunnable);

        safeInvoke(hvacUnreg, hvacMgr, hvacProxy);
        safeInvoke(vendorUnreg, vendorMgr, vendorProxy);
        safeInvoke(sensorUnreg, sensorMgr, sensorProxy);
        safeInvoke(propUnreg, propMgr, propProxy);

        if (currentCar != null && disconn != null) {
            try {
                boolean connected = isConn == null || Boolean.TRUE.equals(isConn.invoke(currentCar));
                if (connected) {
                    disconn.invoke(currentCar);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void initCarPropertyValueReflection() throws Exception {
        if (mValGetPropId != null) return;
        Class<?> valClass = Class.forName("android.car.hardware.CarPropertyValue");
        mValGetPropId = valClass.getMethod("getPropertyId");
        mValGetAreaId = valClass.getMethod("getAreaId");
        mValGetStatus = valClass.getMethod("getStatus");
        mValGetValue = valClass.getMethod("getValue");
    }

    private void initHvacManagerReflection(Object hvacMgr) throws Exception {
        Class<?> cls = hvacMgr.getClass();
        mHvacGetPropertyList = findMethodOrNull(cls, "getPropertyList");
        mHvacGetInt = findMethodOrNull(cls, "getIntProperty", int.class, int.class);
        mHvacGetFloat = findMethodOrNull(cls, "getFloatProperty", int.class, int.class);
        mHvacGetBoolean = findMethodOrNull(cls, "getBooleanProperty", int.class, int.class);
        mHvacSetInt = findMethodOrNull(cls, "setIntProperty", int.class, int.class, int.class);
        mHvacSetFloat = findMethodOrNull(cls, "setFloatProperty", int.class, int.class, float.class);
        mHvacSetBoolean = findMethodOrNull(cls, "setBooleanProperty", int.class, int.class, boolean.class);

        Class<?> cbIface = findInterfaceOrNull("android.car.hardware.hvac.CarHvacManager$CarHvacEventCallback");
        if (cbIface != null) {
            mHvacRegisterCallback = findMethodOrNull(cls, "registerCallback", cbIface);
            mHvacUnregisterCallback = findMethodOrNull(cls, "unregisterCallback", cbIface);
            hvacCallbackProxy = Proxy.newProxyInstance(
                    cbIface.getClassLoader(),
                    new Class<?>[]{cbIface},
                    (proxy, method, args) -> {
                        if (isObjectMethod(method)) {
                            return handleObjectMethod(proxy, method, args);
                        }
                        String mName = method.getName();
                        if ("onChangeEvent".equals(mName) && args != null && args.length >= 1 && args[0] != null) {
                            applyPropertyValue(args[0], false, true);
                        } else if ("onErrorEvent".equals(mName) && args != null && args.length >= 2) {
                            int propId = ((Number) args[0]).intValue();
                            int zone = ((Number) args[1]).intValue();
                            recordErrorEvent("HVAC", propId, zone);
                        }
                        return null;
                    }
            );
        }
    }

    private void initVendorManagerReflection(Object vendorMgr) {
        Class<?> cls = vendorMgr.getClass();
        mVendorGetProperties = findMethodOrNull(cls, "getProperties");
        Class<?> cbIface = findInterfaceOrNull("android.car.hardware.CarVendorExtensionManager$CarVendorExtensionCallback");
        if (cbIface != null) {
            mVendorRegisterCallback = findMethodOrNull(cls, "registerCallback", cbIface);
            mVendorUnregisterCallback = findMethodOrNull(cls, "unregisterCallback", cbIface);
            vendorCallbackProxy = Proxy.newProxyInstance(
                    cbIface.getClassLoader(),
                    new Class<?>[]{cbIface},
                    (proxy, method, args) -> {
                        if (isObjectMethod(method)) {
                            return handleObjectMethod(proxy, method, args);
                        }
                        String mName = method.getName();
                        if ("onChangeEvent".equals(mName) && args != null && args.length >= 1 && args[0] != null) {
                            applyPropertyValue(args[0], false, true);
                        } else if ("onErrorEvent".equals(mName) && args != null && args.length >= 2) {
                            int propId = ((Number) args[0]).intValue();
                            int zone = ((Number) args[1]).intValue();
                            recordErrorEvent("Vendor", propId, zone);
                        }
                        return null;
                    }
            );
        }
    }

    private void initSensorManagerReflection(Object sensorMgr) {
        Class<?> cls = sensorMgr.getClass();
        mSensorGetLatestEvent = findMethodOrNull(cls, "getLatestSensorEvent", int.class);
        Class<?> listenerIface = findInterfaceOrNull("android.car.hardware.CarSensorManager$OnSensorChangedListener");
        if (listenerIface != null) {
            mSensorRegisterListener = findMethodOrNull(cls, "registerListener", listenerIface, int.class, int.class);
            mSensorUnregisterListener = findMethodOrNull(cls, "unregisterListener", listenerIface);
            sensorListenerProxy = Proxy.newProxyInstance(
                    listenerIface.getClassLoader(),
                    new Class<?>[]{listenerIface},
                    (proxy, method, args) -> {
                        if (isObjectMethod(method)) {
                            return handleObjectMethod(proxy, method, args);
                        }
                        if ("onSensorChanged".equals(method.getName()) && args != null && args.length >= 1 && args[0] != null) {
                            applySensorEvent(args[0]);
                        }
                        return null;
                    }
            );
        }
        try {
            Class<?> evtClass = Class.forName("android.car.hardware.CarSensorEvent");
            fSensorType = evtClass.getField("sensorType");
            fSensorFloatValues = evtClass.getField("floatValues");
            fSensorIntValues = evtClass.getField("intValues");
        } catch (Throwable ignored) {
        }
    }

    private void registerOutsideTempSensor(Object sensorMgr) {
        if (mSensorRegisterListener != null && sensorListenerProxy != null) {
            try {
                invokeUnwrapped(mSensorRegisterListener, sensorMgr, sensorListenerProxy,
                        ChanganVehicleProperties.ID_OUTSIDE_AIR_TEMP, 1);
            } catch (Throwable ignored) {
            }
            // Стандартный SENSOR_TYPE_ENV_OUTSIDE_TEMPERATURE (12) в Android CarSensorManager
            try {
                invokeUnwrapped(mSensorRegisterListener, sensorMgr, sensorListenerProxy, 12, 1);
            } catch (Throwable ignored) {
            }
            // Напряжение АКБ/генератора (557845122 / 557903971) через CarSensorManager
            try {
                invokeUnwrapped(mSensorRegisterListener, sensorMgr, sensorListenerProxy,
                        ChanganVehicleProperties.SENSOR_BODY_BATTERY_U_BATT_INFO, 1);
            } catch (Throwable ignored) {
            }
            try {
                invokeUnwrapped(mSensorRegisterListener, sensorMgr, sensorListenerProxy,
                        ChanganVehicleProperties.SENSOR_TYPE_CAR_VOLTAGE_STATUS, 1);
            } catch (Throwable ignored) {
            }
        }
    }

    private void initPropertyManagerReflection(Object mgr) {
        Class<?> mgrClass = mgr.getClass();
        mPropGetPropertyList = findMethodOrNull(mgrClass, "getPropertyList");
        mPropGetProperty = findMethodOrNull(mgrClass, "getProperty", int.class, int.class);
        mPropSetIntProperty = findMethodOrNull(mgrClass, "setIntProperty", int.class, int.class, int.class);
        mPropSetFloatProperty = findMethodOrNull(mgrClass, "setFloatProperty", int.class, int.class, float.class);
        mPropSetBooleanProperty = findMethodOrNull(mgrClass, "setBooleanProperty", int.class, int.class, boolean.class);

        Class<?> callbackIface = findInterfaceOrNull("android.car.hardware.property.CarPropertyManager$CarPropertyEventCallback");
        if (callbackIface != null) {
            mPropRegisterCallback = findMethodOrNull(mgrClass, "registerCallback", callbackIface, int.class, float.class);
            mPropUnregisterCallback = findMethodOrNull(mgrClass, "unregisterCallback", callbackIface);
        }
        if (mPropRegisterCallback == null) {
            Class<?> listenerIface = findInterfaceOrNull("android.car.hardware.property.CarPropertyManager$CarPropertyEventListener");
            if (listenerIface != null) {
                callbackIface = listenerIface;
                mPropRegisterCallback = findMethodOrNull(mgrClass, "registerListener", listenerIface, int.class, float.class);
                mPropUnregisterCallback = findMethodOrNull(mgrClass, "unregisterListener", listenerIface);
            }
        }

        if (callbackIface != null) {
            propertyCallbackProxy = Proxy.newProxyInstance(
                    callbackIface.getClassLoader(),
                    new Class<?>[]{callbackIface},
                    (proxy, method, args) -> {
                        if (isObjectMethod(method)) {
                            return handleObjectMethod(proxy, method, args);
                        }
                        String mName = method.getName();
                        if ("onChangeEvent".equals(mName) && args != null && args.length >= 1 && args[0] != null) {
                            applyPropertyValue(args[0], false, true);
                        } else if ("onErrorEvent".equals(mName) && args != null && args.length >= 2) {
                            int propId = ((Number) args[0]).intValue();
                            int zone = ((Number) args[1]).intValue();
                            recordErrorEvent("HAL", propId, zone);
                        }
                        return null;
                    }
            );
        }
    }

    private static boolean isObjectMethod(Method method) {
        return method.getDeclaringClass() == Object.class;
    }

    private static Object handleObjectMethod(Object proxy, Method method, Object[] args) {
        String name = method.getName();
        if ("hashCode".equals(name)) {
            return System.identityHashCode(proxy);
        }
        if ("equals".equals(name)) {
            return args != null && args.length == 1 && proxy == args[0];
        }
        if ("toString".equals(name)) {
            return proxy.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(proxy));
        }
        return null;
    }

    private int detectHvacProperties(Object hvacMgr) {
        if (mHvacGetPropertyList == null) return 0;
        try {
            Object rawList = invokeUnwrapped(mHvacGetPropertyList, hvacMgr);
            if (!(rawList instanceof List)) return 0;
            List<?> configs = (List<?>) rawList;
            inspectPropertyConfigs(configs);
            return configs.size();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private void detectTempAreaIdFromPropertyManager(Object mgr) {
        if (mPropGetPropertyList == null) return;
        try {
            Object rawList = invokeUnwrapped(mPropGetPropertyList, mgr);
            if (!(rawList instanceof List)) return;
            propManagerConfigInspected = true;
            inspectPropertyConfigs((List<?>) rawList);
        } catch (Throwable ignored) {
        }
    }

    private void inspectPropertyConfigs(List<?> configs) {
        if (configs == null || configs.isEmpty()) return;
        Method mGetPropId = null;
        Method mGetAreaIds = null;
        for (Object cfg : configs) {
            if (cfg == null) continue;
            try {
                if (mGetPropId == null) {
                    mGetPropId = cfg.getClass().getMethod("getPropertyId");
                    mGetAreaIds = cfg.getClass().getMethod("getAreaIds");
                }
                int propId = ((Number) mGetPropId.invoke(cfg)).intValue();
                int[] areas = (int[]) mGetAreaIds.invoke(cfg);
                if (propId == ChanganVehicleProperties.HVAC_TEMPERATURE_SET) {
                    chooseBestTempArea(areas);
                } else if (propId == ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM) {
                    if (areas != null && areas.length > 0) {
                        int chosen = areas[0];
                        for (int a : areas) {
                            if (a == ChanganVehicleProperties.AREA_VEHICLE_GLOBAL) {
                                chosen = a;
                                break;
                            }
                            if (a == ChanganVehicleProperties.AREA_GLOBAL) {
                                chosen = a;
                            }
                        }
                        windshieldHeatArea = chosen;
                    }
                } else if (propId == ChanganVehicleProperties.SENSOR_BODY_BATTERY_U_BATT_INFO) {
                    battPrimaryAreas = areas != null ? areas : new int[0];
                } else if (propId == ChanganVehicleProperties.SENSOR_TYPE_CAR_VOLTAGE_STATUS) {
                    battBackupAreas = areas != null ? areas : new int[0];
                } else if (propId == ChanganVehicleProperties.ID_IP_SRS_FRONT_PSG_OCCUPANCY) {
                    passengerOccInHalConfig = true;
                    passengerOccAreas = areas != null ? areas : new int[0];
                } else if (propId == ChanganVehicleProperties.BODY_BUCKLE_SWITCH_STATUS) {
                    buckleAreas = areas != null ? areas : new int[0];
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void chooseBestTempArea(int[] areas) {
        if (areas == null || areas.length == 0) return;
        int chosen = areas[0];
        for (int a : areas) {
            if (a == ChanganVehicleProperties.AREA_DRIVER) {
                chosen = a;
                break;
            }
            if (a == ChanganVehicleProperties.AREA_FRONT_ROW) {
                chosen = a;
            }
        }
        synchronized (lock) {
            singleZoneTempArea = chosen;
        }
    }

    private void registerAllPropertyCallbacks(Object mgr) {
        synchronized (lock) {
            if (callbacksRegistered) return;
        }
        if (mPropRegisterCallback == null || propertyCallbackProxy == null) {
            synchronized (lock) {
                callbacksRegistered = true;
                state.lastEventLog = "CarPropertyManager подключён (режим опроса)";
            }
            notifyAllListeners();
            return;
        }

        int registeredCount = 0;
        int securityDeniedCount = 0;
        for (int propId : ChanganVehicleProperties.ALL_OBSERVED_PROPERTIES) {
            try {
                Object res = invokeUnwrapped(mPropRegisterCallback, mgr, propertyCallbackProxy, propId, 0.0f);
                if (res == null || Boolean.TRUE.equals(res)) {
                    registeredCount++;
                }
            } catch (Throwable t) {
                Throwable cause = unwrapCause(t);
                if (cause instanceof SecurityException) {
                    securityDeniedCount++;
                }
                Log.d(TAG, "Skip callback " + ChanganVehicleProperties.hex(propId) + ": " + safeMsg(cause));
            }
        }
        if (registeredCount == 0 && securityDeniedCount > 0) {
            handleSecurityException("registerCallback", new SecurityException("All properties denied"));
            return;
        }
        synchronized (lock) {
            callbacksRegistered = true;
            extraSensorsRegistered = true;
            state.lastEventLog = "Подписано свойств: " + registeredCount
                    + "/" + ChanganVehicleProperties.ALL_OBSERVED_PROPERTIES.length;
        }
        notifyAllListeners();
    }

    private void registerExtraSensorCallbacks(Object mgr) {
        synchronized (lock) {
            if (extraSensorsRegistered || callbacksRegistered) return;
        }
        if (mPropRegisterCallback == null || propertyCallbackProxy == null) {
            return;
        }
        int ok = 0;
        for (int propId : ChanganVehicleProperties.EXTRA_CAR_PROPERTY_SENSORS) {
            try {
                Object res = invokeUnwrapped(mPropRegisterCallback, mgr, propertyCallbackProxy, propId, 0.0f);
                if (res == null || Boolean.TRUE.equals(res)) {
                    ok++;
                }
            } catch (Throwable t) {
                Log.d(TAG, "Skip extra callback " + propId + ": " + safeMsg(unwrapCause(t)));
            }
        }
        if (customOccPropId != 0) {
            try {
                invokeUnwrapped(mPropRegisterCallback, mgr, propertyCallbackProxy, customOccPropId, 0.0f);
            } catch (Throwable ignored) {
            }
        }
        synchronized (lock) {
            extraSensorsRegistered = true;
            if (ok > 0) {
                state.lastEventLog = "CarHvac + CarProperty датчики ("
                        + ok + "/" + ChanganVehicleProperties.EXTRA_CAR_PROPERTY_SENSORS.length + ")";
            }
        }
    }

    public void syncAllInitialValues() {
        ioExecutor.execute(() -> readAllClimateProperties(true));
    }

    public void refreshLiveClimateState() {
        ioExecutor.execute(() -> readAllClimateProperties(false));
    }

    public void refreshPassengerSensorsOnly() {
        ioExecutor.execute(() -> {
            Object hvacMgr;
            Object propMgr;
            Object sensorMgr;
            boolean needOutsideTemp;
            synchronized (lock) {
                hvacMgr = hvacManagerObj;
                propMgr = propertyManagerObj;
                sensorMgr = sensorManagerObj;
                needOutsideTemp = (state.getEffectiveOutsideTemp() == null);
            }
            if (needOutsideTemp) {
                if (hvacMgr != null) {
                    readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_IN_OUT_TEMP, ChanganVehicleProperties.AREA_OUTSIDE, true, false);
                } else if (propMgr != null && mPropGetProperty != null) {
                    readPropSafe(propMgr, ChanganVehicleProperties.HVAC_IN_OUT_TEMP, ChanganVehicleProperties.AREA_OUTSIDE, true, false);
                }
            }
            if (sensorMgr != null && mSensorGetLatestEvent != null) {
                readLatestSensorSafe(sensorMgr, ChanganVehicleProperties.ID_OUTSIDE_AIR_TEMP);
                readLatestSensorSafe(sensorMgr, 12);
                readLatestSensorSafe(sensorMgr, ChanganVehicleProperties.ID_IP_SRS_FRONT_PSG_OCCUPANCY);
            }
            if (propMgr != null) {
                readExtraSensorsFromPropertyManager(propMgr);
            }
            synchronized (lock) {
                evaluatePassengerOccupancyLocked();
            }
            notifyAllListeners();
        });
    }

    public void reevaluatePassengerAutoHeat() {
        synchronized (lock) {
            evaluatePassengerOccupancyLocked();
        }
        notifyAllListeners();
    }

    private void readAllClimateProperties(boolean fullInitial) {
        Object hvacMgr;
        Object propMgr;
        Object sensorMgr;
        int tempArea;
        synchronized (lock) {
            hvacMgr = hvacManagerObj;
            propMgr = propertyManagerObj;
            sensorMgr = sensorManagerObj;
            tempArea = singleZoneTempArea;
        }
        if (hvacMgr == null && propMgr == null && sensorMgr == null) return;

        if (sensorMgr != null && mSensorGetLatestEvent != null) {
            readLatestSensorSafe(sensorMgr, ChanganVehicleProperties.ID_OUTSIDE_AIR_TEMP);
            readLatestSensorSafe(sensorMgr, 12);
            readLatestSensorSafe(sensorMgr, ChanganVehicleProperties.SENSOR_BODY_BATTERY_U_BATT_INFO);
            readLatestSensorSafe(sensorMgr, ChanganVehicleProperties.SENSOR_TYPE_CAR_VOLTAGE_STATUS);
        }

        if (hvacMgr != null) {
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_IN_OUT_TEMP, ChanganVehicleProperties.AREA_CABIN, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_IN_OUT_TEMP, ChanganVehicleProperties.AREA_OUTSIDE, true, false);
            if (fullInitial) {
                readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_AIR_QUALITY_IN_OUT_CAR, ChanganVehicleProperties.AREA_CABIN, true, false);
                readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_AIR_QUALITY_IN_OUT_CAR, ChanganVehicleProperties.AREA_OUTSIDE, true, false);
            }
            readHvacIntWithFallback(hvacMgr, ChanganVehicleProperties.ENGINE_COOLAN_TEMPERATURE,
                    ChanganVehicleProperties.AREA_VEHICLE_GLOBAL, ChanganVehicleProperties.AREA_GLOBAL, true, false);

            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_POWER_ON, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_AC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_MAX_AC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_AUTO_ON, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_RECIRC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
            readHvacBooleanSafe(hvacMgr, ChanganVehicleProperties.HVAC_AUTO_RECIRC_ON, ChanganVehicleProperties.AREA_ALL_HVAC, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_FAN_SPEED_ACK, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_FAN_DIRECTION, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);

            readHvacFloatSafe(hvacMgr, ChanganVehicleProperties.HVAC_TEMPERATURE_SET, tempArea, true, false);
            if (tempArea != ChanganVehicleProperties.AREA_DRIVER) {
                readHvacFloatSafe(hvacMgr, ChanganVehicleProperties.HVAC_TEMPERATURE_SET, ChanganVehicleProperties.AREA_DRIVER, true, false);
            }

            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_FRONT, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_REAR, true, false);
            boolean wshRead = readHvacIntWithFallback(hvacMgr, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM,
                    windshieldHeatArea,
                    windshieldHeatArea == ChanganVehicleProperties.AREA_VEHICLE_GLOBAL
                            ? ChanganVehicleProperties.AREA_GLOBAL
                            : ChanganVehicleProperties.AREA_VEHICLE_GLOBAL,
                    true, false);
            readHvacBooleanSafe(hvacMgr, ChanganVehicleProperties.HVAC_MAX_DEFROST_ON, ChanganVehicleProperties.AREA_ALL_HVAC, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_DRIVER, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_PASSENGER, true, false);
            boolean rlRead = readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_REAR_LEFT, true, false);
            boolean rrRead = readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_REAR_RIGHT, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_SEAT_VENTILATION, ChanganVehicleProperties.AREA_DRIVER, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_SEAT_VENTILATION, ChanganVehicleProperties.AREA_PASSENGER, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_STEERING_WHEEL_HEAT, ChanganVehicleProperties.AREA_GLOBAL, true, false);
            readHvacIntWithFallback(hvacMgr, ChanganVehicleProperties.HVAC_ION_GENERATOR_ON,
                    ChanganVehicleProperties.AREA_VEHICLE_GLOBAL, ChanganVehicleProperties.AREA_GLOBAL, true, false);
            readHvacIntWithFallback(hvacMgr, ChanganVehicleProperties.HVAC_AUTO_DEFOG_SWITCH,
                    ChanganVehicleProperties.AREA_VEHICLE_GLOBAL, ChanganVehicleProperties.AREA_GLOBAL, true, false);

            if (propMgr != null && mPropGetProperty != null) {
                if (!wshRead) {
                    readPropWithFallback(propMgr, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM,
                            windshieldHeatArea,
                            windshieldHeatArea == ChanganVehicleProperties.AREA_VEHICLE_GLOBAL
                                    ? ChanganVehicleProperties.AREA_GLOBAL
                                    : ChanganVehicleProperties.AREA_VEHICLE_GLOBAL,
                            true, false);
                }
                if (!rlRead) {
                    readPropSafe(propMgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_REAR_LEFT, true, false);
                }
                if (!rrRead) {
                    readPropSafe(propMgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_REAR_RIGHT, true, false);
                }
            }

            readExtraSensorsFromPropertyManager(propMgr);
            notifyAllListeners();
            return;
        }

        if (propMgr == null || mPropGetProperty == null) {
            notifyAllListeners();
            return;
        }

        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_IN_OUT_TEMP, ChanganVehicleProperties.AREA_CABIN, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_IN_OUT_TEMP, ChanganVehicleProperties.AREA_OUTSIDE, true, false);
        if (fullInitial) {
            readPropSafe(propMgr, ChanganVehicleProperties.HVAC_AIR_QUALITY_IN_OUT_CAR, ChanganVehicleProperties.AREA_CABIN, true, false);
            readPropSafe(propMgr, ChanganVehicleProperties.HVAC_AIR_QUALITY_IN_OUT_CAR, ChanganVehicleProperties.AREA_OUTSIDE, true, false);
        }
        readPropWithFallback(propMgr, ChanganVehicleProperties.ENGINE_COOLAN_TEMPERATURE,
                ChanganVehicleProperties.AREA_VEHICLE_GLOBAL, ChanganVehicleProperties.AREA_GLOBAL, true, false);

        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_POWER_ON, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_AC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_MAX_AC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_AUTO_ON, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_RECIRC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_AUTO_RECIRC_ON, ChanganVehicleProperties.AREA_ALL_HVAC, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_FAN_SPEED_ACK, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_FAN_DIRECTION, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);

        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_TEMPERATURE_SET, tempArea, true, false);
        if (tempArea != ChanganVehicleProperties.AREA_DRIVER) {
            readPropSafe(propMgr, ChanganVehicleProperties.HVAC_TEMPERATURE_SET, ChanganVehicleProperties.AREA_DRIVER, true, false);
        }

        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_FRONT, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_REAR, true, false);
        readPropWithFallback(propMgr, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM,
                ChanganVehicleProperties.AREA_VEHICLE_GLOBAL, ChanganVehicleProperties.AREA_GLOBAL, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_MAX_DEFROST_ON, ChanganVehicleProperties.AREA_ALL_HVAC, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_DRIVER, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_PASSENGER, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_REAR_LEFT, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_REAR_RIGHT, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_SEAT_VENTILATION, ChanganVehicleProperties.AREA_DRIVER, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_SEAT_VENTILATION, ChanganVehicleProperties.AREA_PASSENGER, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_STEERING_WHEEL_HEAT, ChanganVehicleProperties.AREA_GLOBAL, true, false);
        readPropWithFallback(propMgr, ChanganVehicleProperties.HVAC_ION_GENERATOR_ON,
                ChanganVehicleProperties.AREA_VEHICLE_GLOBAL, ChanganVehicleProperties.AREA_GLOBAL, true, false);
        readPropWithFallback(propMgr, ChanganVehicleProperties.HVAC_AUTO_DEFOG_SWITCH,
                ChanganVehicleProperties.AREA_VEHICLE_GLOBAL, ChanganVehicleProperties.AREA_GLOBAL, true, false);

        readExtraSensorsFromPropertyManager(propMgr);
        notifyAllListeners();
    }

    private void readExtraSensorsFromPropertyManager(Object propMgr) {
        if (propMgr == null || mPropGetProperty == null) {
            synchronized (lock) {
                diagPassengerSensor = "нет CarPropertyManager";
                evaluatePassengerOccupancyLocked();
            }
            return;
        }
        readPassengerOccupancyDetailed(propMgr);
        readBuckleSwitchStatuses(propMgr);
        if (customOccPropId != 0) {
            readCustomPassengerSensor(propMgr);
        }
        synchronized (lock) {
            evaluatePassengerOccupancyLocked();
        }
        readVoltageSensorFromPropertyManager(propMgr, ChanganVehicleProperties.SENSOR_BODY_BATTERY_U_BATT_INFO, true, battPrimaryAreas);
        readVoltageSensorFromPropertyManager(propMgr, ChanganVehicleProperties.SENSOR_TYPE_CAR_VOLTAGE_STATUS, false, battBackupAreas);
    }

    private void readPassengerOccupancyDetailed(Object propMgr) {
        int[] candidates = buildOccAreaCandidates(passengerOccAreas);
        String lastErr = null;
        for (int areaId : candidates) {
            try {
                Object val = invokeUnwrapped(mPropGetProperty, propMgr,
                        ChanganVehicleProperties.ID_IP_SRS_FRONT_PSG_OCCUPANCY, areaId);
                if (val == null) {
                    if (lastErr == null) lastErr = "null";
                    continue;
                }
                int status = ((Number) mValGetStatus.invoke(val)).intValue();
                Object raw = mValGetValue.invoke(val);
                if (status == STATUS_AVAILABLE && raw != null) {
                    int occ = asInt(raw, -1);
                    synchronized (lock) {
                        if (customOccPropId == 0) {
                            state.frontPassengerOccupancy = (occ >= 0 && occ != 255) ? occ : null;
                            diagPassengerSensor = "val=" + occ + " (area " + ChanganVehicleProperties.hex(areaId) + ")";
                        }
                    }
                    return;
                }
                lastErr = "sts=" + status + (raw != null ? ", val=" + raw : "");
            } catch (Throwable t) {
                Throwable cause = unwrapCause(t);
                if (cause instanceof SecurityException) {
                    lastErr = "нет прав (Security)";
                } else if (cause instanceof IllegalArgumentException) {
                    lastErr = "не поддерживается HAL";
                } else {
                    lastErr = cause.getClass().getSimpleName();
                }
            }
        }

        // Резервная попытка через CarSensorManager (если прошивка отдаёт 557855997 там)
        Object sensorMgr;
        synchronized (lock) {
            sensorMgr = sensorManagerObj;
        }
        if (sensorMgr != null && mSensorGetLatestEvent != null) {
            try {
                Object evt = invokeUnwrapped(mSensorGetLatestEvent, sensorMgr,
                        ChanganVehicleProperties.ID_IP_SRS_FRONT_PSG_OCCUPANCY);
                if (evt != null && fSensorIntValues != null) {
                    int[] ints = (int[]) fSensorIntValues.get(evt);
                    if (ints != null && ints.length > 0) {
                        synchronized (lock) {
                            if (customOccPropId == 0) {
                                state.frontPassengerOccupancy = (ints[0] >= 0 && ints[0] != 255) ? ints[0] : null;
                                diagPassengerSensor = "CarSensor=" + ints[0];
                            }
                        }
                        return;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        synchronized (lock) {
            if (customOccPropId == 0) {
                state.frontPassengerOccupancy = null;
                if (propManagerConfigInspected && !passengerOccInHalConfig) {
                    diagPassengerSensor = "нет в HAL";
                } else {
                    diagPassengerSensor = lastErr != null ? lastErr : "нет ответа";
                }
            }
        }
    }

    private void readCustomPassengerSensor(Object propMgr) {
        int propId = customOccPropId;
        int areaId = customOccAreaId;
        if (propId == 0) return;
        try {
            Object val = invokeUnwrapped(mPropGetProperty, propMgr, propId, areaId);
            if (val == null) {
                synchronized (lock) {
                    state.frontPassengerOccupancy = null;
                    diagPassengerSensor = "null";
                }
                return;
            }
            int status = ((Number) mValGetStatus.invoke(val)).intValue();
            Object raw = mValGetValue.invoke(val);
            if (status == STATUS_AVAILABLE && raw != null) {
                Integer parsed = extractFirstInt(raw);
                int v = parsed != null ? parsed : asInt(raw, -1);
                synchronized (lock) {
                    state.frontPassengerOccupancy = v;
                    diagPassengerSensor = "val=" + v + " (area " + areaId + ")";
                }
            } else {
                synchronized (lock) {
                    state.frontPassengerOccupancy = null;
                    diagPassengerSensor = "sts=" + status;
                }
            }
        } catch (Throwable t) {
            Throwable cause = unwrapCause(t);
            synchronized (lock) {
                state.frontPassengerOccupancy = null;
                diagPassengerSensor = cause.getClass().getSimpleName();
            }
        }
    }

    private void readBuckleSwitchStatuses(Object propMgr) {
        int[] areas = (buckleAreas != null && buckleAreas.length > 0) ? buckleAreas : new int[]{0, 1, 2, 3, 4};
        for (int areaId : areas) {
            if (areaId < 0 || areaId >= 5) continue;
            try {
                Object val = invokeUnwrapped(mPropGetProperty, propMgr,
                        ChanganVehicleProperties.BODY_BUCKLE_SWITCH_STATUS, areaId);
                if (val == null) continue;
                int status = ((Number) mValGetStatus.invoke(val)).intValue();
                Object raw = mValGetValue.invoke(val);
                if (status == STATUS_AVAILABLE && raw != null) {
                    int bVal = asInt(raw, -1);
                    synchronized (lock) {
                        state.buckleStatuses[areaId] = bVal;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static int[] buildOccAreaCandidates(int[] configuredAreas) {
        Set<Integer> set = new LinkedHashSet<>();
        if (configuredAreas != null) {
            for (int a : configuredAreas) set.add(a);
        }
        set.add(ChanganVehicleProperties.AREA_GLOBAL);
        set.add(ChanganVehicleProperties.AREA_PASSENGER);
        set.add(ChanganVehicleProperties.AREA_DRIVER);
        set.add(ChanganVehicleProperties.AREA_VEHICLE_GLOBAL);
        int[] out = new int[set.size()];
        int i = 0;
        for (Integer a : set) out[i++] = a;
        return out;
    }

    private void readVoltageSensorFromPropertyManager(Object propMgr, int propId, boolean isPrimary, int[] configuredAreas) {
        int[] candidates = buildGlobalAreaCandidates(configuredAreas);
        String diag = "нет";
        for (int areaId : candidates) {
            try {
                Object val = invokeUnwrapped(mPropGetProperty, propMgr, propId, areaId);
                if (val == null) {
                    diag = "null";
                    continue;
                }
                int status = ((Number) mValGetStatus.invoke(val)).intValue();
                Object raw = mValGetValue.invoke(val);
                if (status == STATUS_AVAILABLE && raw instanceof Number) {
                    int rawInt = asVoltageRawInt(raw);
                    synchronized (lock) {
                        handleVoltageRawLocked(isPrimary, rawInt);
                    }
                    return;
                }
                diag = "sts=" + status + (raw != null ? "/val=" + raw : "");
            } catch (Throwable t) {
                Throwable cause = unwrapCause(t);
                if (cause instanceof SecurityException) {
                    diag = "нет прав";
                } else {
                    diag = cause.getClass().getSimpleName();
                }
            }
        }
        synchronized (lock) {
            if (isPrimary) {
                diagBattPrimary = diag;
            } else {
                diagBattBackup = diag;
            }
            refreshVoltageDiagLocked();
        }
    }

    private static int[] buildGlobalAreaCandidates(int[] configuredAreas) {
        if (configuredAreas == null || configuredAreas.length == 0) {
            return new int[]{ChanganVehicleProperties.AREA_GLOBAL, ChanganVehicleProperties.AREA_VEHICLE_GLOBAL};
        }
        int[] out = new int[configuredAreas.length + 2];
        int idx = 0;
        for (int a : configuredAreas) {
            out[idx++] = a;
        }
        out[idx++] = ChanganVehicleProperties.AREA_GLOBAL;
        out[idx] = ChanganVehicleProperties.AREA_VEHICLE_GLOBAL;
        return out;
    }

    private boolean readHvacIntWithFallback(Object hvacMgr, int propId, int primaryArea, int fallbackArea, boolean fromPoll, boolean notify) {
        if (readHvacIntSafe(hvacMgr, propId, primaryArea, fromPoll, notify)) {
            return true;
        }
        if (fallbackArea != primaryArea) {
            return readHvacIntSafe(hvacMgr, propId, fallbackArea, fromPoll, notify);
        }
        return false;
    }

    private boolean readHvacIntSafe(Object hvacMgr, int propId, int areaId, boolean fromPoll, boolean notify) {
        if (mHvacGetInt == null) return false;
        try {
            Object raw = invokeUnwrapped(mHvacGetInt, hvacMgr, propId, areaId);
            if (raw != null) {
                applyDirectValue(propId, areaId, true, raw, fromPoll, notify);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void readHvacFloatSafe(Object hvacMgr, int propId, int areaId, boolean fromPoll, boolean notify) {
        if (mHvacGetFloat == null) return;
        try {
            Object raw = invokeUnwrapped(mHvacGetFloat, hvacMgr, propId, areaId);
            if (raw != null) {
                applyDirectValue(propId, areaId, true, raw, fromPoll, notify);
            }
        } catch (Throwable ignored) {
        }
    }

    private void readHvacBooleanSafe(Object hvacMgr, int propId, int areaId, boolean fromPoll, boolean notify) {
        if (mHvacGetBoolean != null) {
            try {
                Object raw = invokeUnwrapped(mHvacGetBoolean, hvacMgr, propId, areaId);
                if (raw != null) {
                    applyDirectValue(propId, areaId, true, raw, fromPoll, notify);
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
        readHvacIntSafe(hvacMgr, propId, areaId, fromPoll, notify);
    }

    private void readLatestSensorSafe(Object sensorMgr, int sensorType) {
        try {
            Object evt = invokeUnwrapped(mSensorGetLatestEvent, sensorMgr, sensorType);
            if (evt != null) {
                applySensorEvent(evt);
            }
        } catch (Throwable ignored) {
        }
    }

    private void applySensorEvent(Object sensorEvent) {
        try {
            if (fSensorType == null) return;
            int type = ((Number) fSensorType.get(sensorEvent)).intValue();
            if (type == ChanganVehicleProperties.SENSOR_BODY_BATTERY_U_BATT_INFO
                    || type == ChanganVehicleProperties.SENSOR_TYPE_CAR_VOLTAGE_STATUS) {
                Integer rawInt = null;
                if (fSensorFloatValues != null) {
                    float[] floats = (float[]) fSensorFloatValues.get(sensorEvent);
                    if (floats != null && floats.length > 0 && floats[0] > 0.0f) {
                        rawInt = asVoltageRawInt(floats[0]);
                    }
                }
                if (rawInt == null && fSensorIntValues != null) {
                    int[] ints = (int[]) fSensorIntValues.get(sensorEvent);
                    if (ints != null && ints.length > 0) {
                        rawInt = ints[0];
                    }
                }
                if (rawInt != null) {
                    synchronized (lock) {
                        handleVoltageRawLocked(
                                type == ChanganVehicleProperties.SENSOR_BODY_BATTERY_U_BATT_INFO,
                                rawInt
                        );
                    }
                    notifyAllListeners();
                }
                return;
            }
            if (type != ChanganVehicleProperties.ID_OUTSIDE_AIR_TEMP && type != 12) {
                return;
            }
            Float outside = null;
            if (fSensorFloatValues != null) {
                float[] floats = (float[]) fSensorFloatValues.get(sensorEvent);
                if (floats != null && floats.length > 0) {
                    outside = parseValidAmbientFloat(floats[0]);
                }
            }
            if (outside == null && fSensorIntValues != null) {
                int[] ints = (int[]) fSensorIntValues.get(sensorEvent);
                if (ints != null && ints.length > 0) {
                    outside = parseValidAmbientFloat(ints[0]);
                }
            }
            if (outside != null) {
                synchronized (lock) {
                    state.outsideTemp = outside;
                    state.canSensorsActive = true;
                    evaluatePassengerOccupancyLocked();
                }
                notifyAllListeners();
            }
        } catch (Throwable ignored) {
        }
    }

    private void readPropWithFallback(Object mgr, int propId, int primaryArea, int fallbackArea, boolean fromPoll, boolean notify) {
        if (!readPropSafe(mgr, propId, primaryArea, fromPoll, notify) && fallbackArea != primaryArea) {
            readPropSafe(mgr, propId, fallbackArea, fromPoll, notify);
        }
    }

    private boolean readPropSafe(Object mgr, int propId, int areaId, boolean fromPoll, boolean notify) {
        try {
            Object val = invokeUnwrapped(mPropGetProperty, mgr, propId, areaId);
            if (val != null) {
                applyPropertyValue(val, fromPoll, notify);
                return true;
            }
        } catch (Throwable t) {
            Log.d(TAG, "Skip readProp " + ChanganVehicleProperties.hex(propId) + ": " + safeMsg(unwrapCause(t)));
        }
        return false;
    }

    private void applyPropertyValue(Object propValue, boolean fromPoll, boolean notify) {
        try {
            int propId = ((Number) mValGetPropId.invoke(propValue)).intValue();
            int areaId = ((Number) mValGetAreaId.invoke(propValue)).intValue();
            int status = ((Number) mValGetStatus.invoke(propValue)).intValue();
            boolean isAvailable = (status == STATUS_AVAILABLE);
            Object raw = mValGetValue.invoke(propValue);
            applyDirectValue(propId, areaId, isAvailable, raw, fromPoll, notify);
        } catch (Throwable ignored) {
        }
    }

    private void applyDirectValue(int propId, int areaId, boolean isAvailable, Object raw, boolean fromPoll, boolean notify) {
        long now = System.currentTimeMillis();
        synchronized (lock) {
            switch (propId) {
                case ChanganVehicleProperties.HVAC_IN_OUT_TEMP: {
                    Float temp = isAvailable
                            ? ChanganVehicleProperties.decodeInOutTemp(asInt(raw, ChanganVehicleProperties.INVALID_TEMP_SENTINEL))
                            : null;
                    if (areaId == ChanganVehicleProperties.AREA_CABIN) {
                        state.cabinTemp = temp;
                    } else if (areaId == ChanganVehicleProperties.AREA_OUTSIDE
                            || areaId == ChanganVehicleProperties.AREA_OUTSIDE_ALT) {
                        if (temp != null || state.outsideTemp == null) {
                            state.outsideTemp = temp;
                        }
                    }
                    state.canSensorsActive = (state.cabinTemp != null || state.outsideTemp != null || state.coolantTemp != null);
                    evaluatePassengerOccupancyLocked();
                    break;
                }
                case ChanganVehicleProperties.ENGINE_COOLAN_TEMPERATURE: {
                    Integer coolant = isAvailable
                            ? ChanganVehicleProperties.decodeCoolantTemp(asInt(raw, ChanganVehicleProperties.INVALID_TEMP_SENTINEL))
                            : null;
                    if (coolant != null || state.coolantTemp == null) {
                        state.coolantTemp = coolant;
                    }
                    state.canSensorsActive = (state.cabinTemp != null || state.outsideTemp != null || state.coolantTemp != null);
                    break;
                }
                case ChanganVehicleProperties.ID_OUTSIDE_AIR_TEMP: {
                    Float temp = isAvailable ? parseValidAmbientFloat(raw) : null;
                    if (temp != null) {
                        state.outsideTemp = temp;
                        state.canSensorsActive = true;
                        evaluatePassengerOccupancyLocked();
                    }
                    break;
                }
                case ChanganVehicleProperties.ID_IP_SRS_FRONT_PSG_OCCUPANCY: {
                    if (isAvailable && raw != null) {
                        int occ = asInt(raw, -1);
                        if (customOccPropId == 0) {
                            state.frontPassengerOccupancy = (occ >= 0 && occ != 255) ? occ : null;
                            diagPassengerSensor = "val=" + occ + " (area " + ChanganVehicleProperties.hex(areaId) + ")";
                            evaluatePassengerOccupancyLocked();
                        }
                    }
                    break;
                }
                case ChanganVehicleProperties.BODY_BUCKLE_SWITCH_STATUS: {
                    if (isAvailable && raw != null && areaId >= 0 && areaId < 5) {
                        int bVal = asInt(raw, -1);
                        state.buckleStatuses[areaId] = bVal;
                        if (customOccPropId == ChanganVehicleProperties.BODY_BUCKLE_SWITCH_STATUS
                                && areaId == customOccAreaId) {
                            state.frontPassengerOccupancy = bVal;
                            diagPassengerSensor = "val=" + bVal + " (area " + areaId + ")";
                        }
                        evaluatePassengerOccupancyLocked();
                    }
                    break;
                }
                case ChanganVehicleProperties.SENSOR_BODY_BATTERY_U_BATT_INFO: {
                    if (isAvailable && raw instanceof Number) {
                        handleVoltageRawLocked(true, asVoltageRawInt(raw));
                    }
                    break;
                }
                case ChanganVehicleProperties.SENSOR_TYPE_CAR_VOLTAGE_STATUS: {
                    if (isAvailable && raw instanceof Number) {
                        handleVoltageRawLocked(false, asVoltageRawInt(raw));
                    }
                    break;
                }
                case ChanganVehicleProperties.HVAC_AIR_QUALITY_IN_OUT_CAR: {
                    Integer aq = isAvailable ? parseValidAirQuality(raw) : null;
                    if (areaId == ChanganVehicleProperties.AREA_CABIN) {
                        state.airQualityIn = aq;
                    } else if (areaId == ChanganVehicleProperties.AREA_OUTSIDE
                            || areaId == ChanganVehicleProperties.AREA_OUTSIDE_ALT) {
                        state.airQualityOut = aq;
                    }
                    break;
                }
                case ChanganVehicleProperties.HU_ENVIRONMENTAL_TEMP:
                    // Игнорируем HU_ENVIRONMENTAL_TEMP, чтобы сырые значения не портили температуру улицы
                    break;
                case ChanganVehicleProperties.HVAC_DISPLAY_REQ:
                    if (isAvailable && asInt(raw, 0) == 1) {
                        state.lastEventLog = "Табло штатного климата синхронизировано";
                    }
                    break;
                case ChanganVehicleProperties.HVAC_POWER_ON:
                    if (isAvailable) {
                        state.powerOn = (asInt(raw, 0) == 2) || (state.fanSpeedAck > 0);
                    }
                    break;
                case ChanganVehicleProperties.HVAC_AC_ON:
                    if (isAvailable) state.acOn = (asInt(raw, 0) == 2);
                    break;
                case ChanganVehicleProperties.HVAC_MAX_AC_ON:
                    if (isAvailable) state.maxAcOn = (asInt(raw, 0) == 2);
                    break;
                case ChanganVehicleProperties.HVAC_AUTO_ON:
                    if (isAvailable) state.autoOn = (asInt(raw, 0) == 2);
                    break;
                case ChanganVehicleProperties.HVAC_RECIRC_ON:
                    // В Changan: 0 = внутренняя рециркуляция ВКЛ, 1 = забор снаружи
                    if (isAvailable) state.recircOn = (asInt(raw, 1) == 0);
                    break;
                case ChanganVehicleProperties.HVAC_AUTO_RECIRC_ON:
                    if (isAvailable) state.autoRecircOn = asBoolean(raw, false);
                    break;
                case ChanganVehicleProperties.HVAC_FAN_SPEED:
                    if (isAvailable && now >= state.fanTargetLockUntilMs && state.fanSpeedAck == 0) {
                        state.fanSpeedTarget = clamp(asInt(raw, 0), 0, ChanganVehicleProperties.FAN_SPEED_MAX);
                    }
                    break;
                case ChanganVehicleProperties.HVAC_FAN_SPEED_ADJUST: {
                    if (isAvailable && (!fromPoll || now >= state.fanTargetLockUntilMs)) {
                        int val = asInt(raw, -1);
                        if (val >= 0 && val <= ChanganVehicleProperties.FAN_SPEED_MAX) {
                            state.fanSpeedTarget = val;
                        }
                    }
                    break;
                }
                case ChanganVehicleProperties.HVAC_FAN_SPEED_ACK:
                    if (isAvailable) {
                        int ack = clamp(asInt(raw, 0), 0, ChanganVehicleProperties.FAN_SPEED_MAX);
                        state.fanSpeedAck = ack;
                        boolean lockExpired = now >= state.fanTargetLockUntilMs;
                        if (ack == state.fanSpeedTarget) {
                            state.fanTargetLockUntilMs = 0L;
                            state.powerOn = (ack > 0);
                        } else if (!fromPoll && lockExpired) {
                            state.fanSpeedTarget = ack;
                            state.fanTargetLockUntilMs = 0L;
                            state.powerOn = (ack > 0);
                        } else if (lockExpired) {
                            state.fanSpeedTarget = ack;
                            state.fanTargetLockUntilMs = 0L;
                            state.powerOn = (ack > 0);
                        } else {
                            state.powerOn = (state.fanSpeedTarget > 0) || (ack > 0);
                        }
                    }
                    break;
                case ChanganVehicleProperties.HVAC_FAN_DIRECTION:
                    if (isAvailable) state.fanDirection = asInt(raw, ChanganVehicleProperties.FAN_DIR_FACE);
                    break;
                case ChanganVehicleProperties.HVAC_TEMPERATURE_SET: {
                    if (isAvailable) {
                        Float t = parseValidSetTemp(raw);
                        boolean acceptArea = (areaId == singleZoneTempArea
                                || areaId == ChanganVehicleProperties.AREA_DRIVER
                                || areaId == ChanganVehicleProperties.AREA_FRONT_ROW
                                || areaId == ChanganVehicleProperties.AREA_ALL_HVAC
                                || state.targetTempSet == null);
                        if (t != null && acceptArea) {
                            boolean sameAsTarget = state.targetTempSet != null && Math.abs(t - state.targetTempSet) < 0.1f;
                            if (!fromPoll || now >= tempAdjustLockUntilMs || sameAsTarget) {
                                state.targetTempSet = t;
                                if (sameAsTarget) {
                                    tempAdjustLockUntilMs = 0L;
                                }
                            }
                        }
                    }
                    break;
                }
                case ChanganVehicleProperties.HVAC_DEFROSTER:
                    if (isAvailable) {
                        boolean on = (asInt(raw, 0) == 2);
                        if (areaId == ChanganVehicleProperties.AREA_WINDSHIELD_FRONT) {
                            state.frontDefrostOn = on;
                        } else if (areaId == ChanganVehicleProperties.AREA_WINDSHIELD_REAR) {
                            state.rearDefrostOn = on;
                        }
                    }
                    break;
                case ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM:
                    // В штатном APK (FrontAirPresenter): 1 = ВКЛ, 2 = ВЫКЛ
                    if (isAvailable) {
                        state.windshieldHeatOn = (asInt(raw, 2) == 1);
                    }
                    break;
                case ChanganVehicleProperties.HVAC_MAX_DEFROST_ON:
                    if (isAvailable) state.maxDefrostOn = asBoolean(raw, false);
                    break;
                case ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE:
                    if (isAvailable) {
                        int rawLvl = asInt(raw, 0);
                        if (areaId == ChanganVehicleProperties.AREA_DRIVER) {
                            state.driverSeatHeat = clamp(rawLvl, 0, 3);
                        } else if (areaId == ChanganVehicleProperties.AREA_PASSENGER) {
                            state.passengerSeatHeat = clamp(rawLvl, 0, 3);
                        } else if (areaId == ChanganVehicleProperties.AREA_REAR_LEFT) {
                            state.rearLeftSeatHeat = clamp(rawLvl, 0, 2);
                        } else if (areaId == ChanganVehicleProperties.AREA_REAR_RIGHT) {
                            state.rearRightSeatHeat = clamp(rawLvl, 0, 2);
                        }
                    }
                    break;
                case ChanganVehicleProperties.HVAC_SEAT_VENTILATION:
                    if (isAvailable) {
                        int lvl = clamp(asInt(raw, 0), 0, 3);
                        if (areaId == ChanganVehicleProperties.AREA_DRIVER) {
                            state.driverSeatVent = lvl;
                        } else if (areaId == ChanganVehicleProperties.AREA_PASSENGER) {
                            state.passengerSeatVent = lvl;
                        }
                    }
                    break;
                case ChanganVehicleProperties.HVAC_STEERING_WHEEL_HEAT:
                    if (isAvailable) state.steeringWheelHeat = clamp(asInt(raw, 0), -2, 2);
                    break;
                case ChanganVehicleProperties.HVAC_ION_GENERATOR_ON:
                    if (isAvailable) state.ionizerOn = (asInt(raw, 0) == 2);
                    break;
                case ChanganVehicleProperties.HVAC_AUTO_DEFOG_SWITCH:
                    if (isAvailable) state.autoDefogOn = (asInt(raw, 0) == 2);
                    break;
                default:
                    if (customOccPropId != 0 && propId == customOccPropId && areaId == customOccAreaId
                            && isAvailable && raw != null) {
                        Integer parsed = extractFirstInt(raw);
                        int occ = parsed != null ? parsed : asInt(raw, -1);
                        state.frontPassengerOccupancy = occ;
                        diagPassengerSensor = "val=" + occ + " (area " + areaId + ")";
                        evaluatePassengerOccupancyLocked();
                    }
                    break;
            }
        }
        if (notify) {
            notifyAllListeners();
        }
    }

    private void handleVoltageRawLocked(boolean isPrimary, int rawVal) {
        if (rawVal < 0) return;
        int propId = isPrimary
                ? ChanganVehicleProperties.SENSOR_BODY_BATTERY_U_BATT_INFO
                : ChanganVehicleProperties.SENSOR_TYPE_CAR_VOLTAGE_STATUS;
        Float decoded = ChanganVehicleProperties.decodeBoardVoltageForProperty(propId, rawVal);
        String diagEntry = decoded != null ? ("raw=" + rawVal) : ("код=" + rawVal);
        if (isPrimary) {
            lastRawBattPrimary = rawVal;
            diagBattPrimary = diagEntry;
        } else {
            lastRawBattBackup = rawVal;
            diagBattBackup = diagEntry;
        }

        Float primaryVolts = lastRawBattPrimary != null
                ? ChanganVehicleProperties.decodeBoardVoltageForProperty(
                        ChanganVehicleProperties.SENSOR_BODY_BATTERY_U_BATT_INFO, lastRawBattPrimary)
                : null;
        Float backupVolts = lastRawBattBackup != null
                ? ChanganVehicleProperties.decodeBoardVoltageForProperty(
                        ChanganVehicleProperties.SENSOR_TYPE_CAR_VOLTAGE_STATUS, lastRawBattBackup)
                : null;

        if (primaryVolts != null) {
            state.boardVoltage = primaryVolts;
            state.boardVoltageRaw = lastRawBattPrimary;
            state.boardVoltageSource = "557845122";
        } else if (backupVolts != null) {
            state.boardVoltage = backupVolts;
            state.boardVoltageRaw = lastRawBattBackup;
            state.boardVoltageSource = "557903971";
        } else {
            state.boardVoltage = null;
            state.boardVoltageRaw = lastRawBattPrimary != null ? lastRawBattPrimary : lastRawBattBackup;
            state.boardVoltageSource = "";
        }
        refreshVoltageDiagLocked();
    }

    private void refreshVoltageDiagLocked() {
        state.boardVoltageDiag = "0a82:" + diagBattPrimary + " | f063:" + diagBattBackup;
    }

    private void evaluatePassengerOccupancyLocked() {
        int customProp = customOccPropId;
        int triggerVal = (customProp != 0) ? customOccTriggerVal : 1;
        String sensorLabel = (customProp != 0)
                ? (ChanganVehicleProperties.hex(customProp) + "[" + customOccAreaId + "]")
                : "557855997";

        SharedPreferences prefs = appContext.getSharedPreferences("seat_prefs", Context.MODE_PRIVATE);
        boolean autoStart = prefs.getBoolean("auto_start", false);
        Float outside = state.getEffectiveOutsideTemp();
        int threshold = prefs.getInt("temp_threshold", 5);
        int targetLevel = clamp(prefs.getInt("auto_start_level", 3), 1, 3);

        Integer occ = state.frontPassengerOccupancy;
        String beltStr = formatBuckleSummaryLocked();
        boolean matched = (occ != null && occ == triggerVal);
        state.passengerTriggerMatched = matched;

        if (passengerAutoHeatDoneThisTrip) {
            occupancyOneSinceMs = 0L;
            state.passengerSensorDiag = sensorLabel + "=" + (occ != null ? occ : diagPassengerSensor)
                    + " · уже сработал в поездке" + beltStr;
            return;
        }

        if (!matched) {
            occupancyOneSinceMs = 0L;
            mainHandler.removeCallbacks(passengerAutoHeatCheckRunnable);
            String reason;
            if (occ == null) {
                reason = diagPassengerSensor;
            } else if (!autoStart) {
                reason = "автозапуск ВЫКЛ";
            } else {
                reason = "свободно (ждём " + triggerVal + ")";
            }
            state.passengerSensorDiag = sensorLabel + ": " + (occ != null ? occ : "--")
                    + " (" + reason + ")" + beltStr;
            return;
        }

        long nowElapsed = SystemClock.elapsedRealtime();
        if (occupancyOneSinceMs == 0L) {
            occupancyOneSinceMs = nowElapsed;
            mainHandler.removeCallbacks(passengerAutoHeatCheckRunnable);
            mainHandler.postDelayed(passengerAutoHeatCheckRunnable, PASSENGER_OCCUPANCY_HOLD_MS + 100L);
        }

        long elapsed = nowElapsed - occupancyOneSinceMs;
        if (elapsed < PASSENGER_OCCUPANCY_HOLD_MS) {
            String extra = !autoStart ? " · автозапуск ВЫКЛ" : "";
            state.passengerSensorDiag = sensorLabel + "=" + occ
                    + String.format(Locale.US, " · удержание %.1f/3.5с", elapsed / 1000.0f)
                    + extra + beltStr;
            return;
        }

        if (!autoStart) {
            state.passengerSensorDiag = sensorLabel + "=" + occ
                    + " · СТОП: автозапуск в настройках ВЫКЛ" + beltStr;
            return;
        }
        if (outside == null) {
            state.passengerSensorDiag = sensorLabel + "=" + occ
                    + " · СТОП: нет темп. улицы" + beltStr;
            return;
        }
        if (outside > threshold) {
            state.passengerSensorDiag = sensorLabel + "=" + occ
                    + " · СТОП: улица " + ChanganVehicleProperties.formatSensorTemp(outside)
                    + " > порога " + threshold + "°C" + beltStr;
            return;
        }

        passengerAutoHeatDoneThisTrip = true;
        state.passengerAutoHeatTriggered = true;
        state.passengerSensorDiag = sensorLabel + "=" + occ
                + " · автоподогрев ВКЛ (ур. " + targetLevel + ")" + beltStr;
        state.lastEventLog = "Автоподогрев пассажира (" + sensorLabel + "=" + occ + " > 3.5с): уровень " + targetLevel;

        mainHandler.removeCallbacks(passengerAutoHeatCheckRunnable);
        mainHandler.post(() -> {
            prefs.edit().putInt("passenger_level", targetLevel).apply();
            if (state.connectionStatus == ClimateState.ConnectionStatus.CONNECTED) {
                setSeatHeat(ChanganVehicleProperties.AREA_PASSENGER, targetLevel);
            } else {
                SeatAccessibilityService svc = SeatAccessibilityService.getInstance();
                if (svc != null) {
                    int taps = MainActivity.computeTaps(0, targetLevel, true);
                    if (taps > 0) {
                        svc.triggerSeatHeat(SeatAccessibilityService.ZONE_PASSENGER, 0, taps, true);
                    }
                }
            }
        });
    }

    private String formatBuckleSummaryLocked() {
        StringBuilder sb = new StringBuilder();
        boolean any = false;
        for (int i = 0; i < state.buckleStatuses.length; i++) {
            int v = state.buckleStatuses[i];
            if (v >= 0) {
                if (any) sb.append(' ');
                sb.append(i).append(':').append(v);
                any = true;
            }
        }
        if (!any) return "";
        return " · ремни[" + sb + "]";
    }

    private void verifyPassengerOccupancyAutoHeat() {
        synchronized (lock) {
            evaluatePassengerOccupancyLocked();
        }
        notifyAllListeners();
    }

    public void captureHalSnapshot(SnapshotCallback callback) {
        if (callback == null) return;
        ioExecutor.execute(() -> {
            Object propMgr;
            Object hvacMgr;
            synchronized (lock) {
                propMgr = propertyManagerObj;
                hvacMgr = hvacManagerObj;
            }
            if (propMgr == null || mPropGetPropertyList == null || mPropGetProperty == null) {
                String err = (hvacMgr != null)
                        ? "CarPropertyManager не подключён (доступен только HVAC)"
                        : "CarPropertyManager недоступен (нет прав или стенд)";
                mainHandler.post(() -> callback.onSnapshotReady(Collections.emptyList(), err));
                return;
            }
            try {
                Object rawList = invokeUnwrapped(mPropGetPropertyList, propMgr);
                if (!(rawList instanceof List)) {
                    mainHandler.post(() -> callback.onSnapshotReady(Collections.emptyList(), "getPropertyList вернул пусто"));
                    return;
                }
                List<?> configs = (List<?>) rawList;
                List<HalPropertySnapshot> result = new ArrayList<>();
                Method mGetPropId = null;
                Method mGetAreaIds = null;
                for (Object cfg : configs) {
                    if (cfg == null) continue;
                    try {
                        if (mGetPropId == null) {
                            mGetPropId = cfg.getClass().getMethod("getPropertyId");
                            mGetAreaIds = cfg.getClass().getMethod("getAreaIds");
                        }
                        int propId = ((Number) mGetPropId.invoke(cfg)).intValue();
                        int[] areas = (int[]) mGetAreaIds.invoke(cfg);
                        if (areas == null || areas.length == 0) {
                            areas = new int[]{0};
                        }
                        for (int areaId : areas) {
                            try {
                                Object val = invokeUnwrapped(mPropGetProperty, propMgr, propId, areaId);
                                if (val == null) continue;
                                int status = ((Number) mValGetStatus.invoke(val)).intValue();
                                Object raw = mValGetValue.invoke(val);
                                String valStr = formatHalRawValue(raw);
                                Integer intVal = extractFirstInt(raw);
                                result.add(new HalPropertySnapshot(propId, areaId, status, valStr, intVal));
                            } catch (Throwable ignored) {
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
                Collections.sort(result, new Comparator<HalPropertySnapshot>() {
                    @Override
                    public int compare(HalPropertySnapshot a, HalPropertySnapshot b) {
                        int c = Integer.compare(a.propId, b.propId);
                        return c != 0 ? c : Integer.compare(a.areaId, b.areaId);
                    }
                });
                mainHandler.post(() -> callback.onSnapshotReady(result, null));
            } catch (Throwable t) {
                String msg = safeMsg(unwrapCause(t));
                mainHandler.post(() -> callback.onSnapshotReady(Collections.emptyList(), msg));
            }
        });
    }

    public String getPassengerDiagnosticsSummary() {
        SharedPreferences prefs = appContext.getSharedPreferences("seat_prefs", Context.MODE_PRIVATE);
        boolean autoStart = prefs.getBoolean("auto_start", false);
        int threshold = prefs.getInt("temp_threshold", 5);
        int autoLvl = clamp(prefs.getInt("auto_start_level", 3), 1, 3);
        synchronized (lock) {
            StringBuilder sb = new StringBuilder();
            sb.append("CarService: ").append(state.connectionStatus)
                    .append(" (CarProperty=").append(propertyManagerObj != null ? "OK" : "НЕТ")
                    .append(", CarSensor=").append(sensorManagerObj != null ? "OK" : "НЕТ").append(")\n");
            sb.append("557855997 (0x214034fd) в списке HAL: ").append(passengerOccInHalConfig ? "ДА" : "НЕТ")
                    .append(" · статус: ").append(diagPassengerSensor).append("\n");
            if (customOccPropId != 0) {
                sb.append("Назначен свой датчик: ")
                        .append(ChanganVehicleProperties.hex(customOccPropId))
                        .append(" (").append(customOccPropId & 0xFFFFFFFFL).append(")")
                        .append(" Area=").append(customOccAreaId)
                        .append(" Ждём=").append(customOccTriggerVal).append("\n");
            }
            sb.append("Ремни 0x29403429 (Area 0..4):");
            for (int i = 0; i < state.buckleStatuses.length; i++) {
                sb.append(" [").append(i).append("]=")
                        .append(state.buckleStatuses[i] >= 0 ? state.buckleStatuses[i] : "--");
            }
            sb.append("\nУсловия: автозапуск=").append(autoStart ? "ВКЛ" : "ВЫКЛ")
                    .append(", улица=").append(ChanganVehicleProperties.formatSensorTemp(state.getEffectiveOutsideTemp()))
                    .append(", порог ≤ ").append(threshold).append("°C")
                    .append(", уровень=").append(autoLvl);
            if (passengerAutoHeatDoneThisTrip) {
                sb.append(" (сработал в поездке)");
            }
            return sb.toString();
        }
    }

    private static String formatHalRawValue(Object raw) {
        if (raw == null) return "null";
        if (raw instanceof Number || raw instanceof Boolean || raw instanceof String) {
            return String.valueOf(raw);
        }
        if (raw.getClass().isArray()) {
            int len = Array.getLength(raw);
            int max = Math.min(len, 64);
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < max; i++) {
                if (i > 0) sb.append(",");
                sb.append(Array.get(raw, i));
            }
            if (len > max) sb.append(",…(").append(len).append(")");
            sb.append("]");
            return sb.toString();
        }
        return String.valueOf(raw);
    }

    private static Integer extractFirstInt(Object raw) {
        if (raw instanceof Number) return ((Number) raw).intValue();
        if (raw instanceof Boolean) return ((Boolean) raw) ? 1 : 0;
        if (raw != null && raw.getClass().isArray() && Array.getLength(raw) > 0) {
            Object first = Array.get(raw, 0);
            if (first instanceof Number) return ((Number) first).intValue();
        }
        return null;
    }

    public void setPower(boolean on) {
        boolean curPower;
        int curAck;
        synchronized (lock) {
            curPower = state.powerOn;
            curAck = state.fanSpeedAck;
        }
        if (!on) {
            synchronized (lock) {
                fanAdjustGeneration++;
                state.fanTargetLockUntilMs = System.currentTimeMillis() + 1400L;
                state.fanSpeedTarget = 0;
                state.fanSpeedAck = 0;
                state.powerOn = false;
            }
            if (curAck > 0) {
                sendInt(ChanganVehicleProperties.HVAC_FAN_SPEED_ACK, ChanganVehicleProperties.AREA_FRONT_ROW, 0, null);
            }
            sendInt(ChanganVehicleProperties.HVAC_POWER_ON, ChanganVehicleProperties.AREA_FRONT_ROW, 3, null);
            scheduleVerifyFanAck(260L);
        } else if (!curPower) {
            sendInt(ChanganVehicleProperties.HVAC_POWER_ON, ChanganVehicleProperties.AREA_FRONT_ROW, 3,
                    () -> state.powerOn = true);
            scheduleVerifyFanAck(260L);
        }
    }

    public void setAc(boolean on) {
        boolean cur;
        synchronized (lock) {
            cur = state.acOn;
        }
        if (on != cur) {
            sendInt(ChanganVehicleProperties.HVAC_AC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, 3,
                    () -> state.acOn = on);
        }
    }

    public void setMaxAc(boolean on) {
        if (on) {
            synchronized (lock) {
                maxAcPrevTemp = state.targetTempSet != null ? state.targetTempSet : 22.0f;
                maxAcPrevFan = state.getEffectiveFanSpeed();
                maxAcPrevDir = state.fanDirection;
                maxAcPrevAc = state.acOn;
                maxAcPrevRecirc = state.recircOn;
                maxAcCompositeApplied = false;
            }
            sendInt(ChanganVehicleProperties.HVAC_MAX_AC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, 2,
                    () -> state.maxAcOn = true);
            mainHandler.postDelayed(() -> {
                boolean needComposite;
                boolean needAc;
                boolean needRecirc;
                synchronized (lock) {
                    if (!state.maxAcOn) return;
                    needComposite = (state.fanSpeedAck < ChanganVehicleProperties.FAN_SPEED_MAX)
                            || (state.targetTempSet == null || state.targetTempSet > 18.0f);
                    needAc = !state.acOn;
                    needRecirc = !state.recircOn;
                    if (needComposite) {
                        maxAcCompositeApplied = true;
                    }
                }
                if (needComposite) {
                    setClimateTemp(ChanganVehicleProperties.TEMP_MIN_C);
                    setFanSpeed(ChanganVehicleProperties.FAN_SPEED_MAX);
                    setFanDirection(ChanganVehicleProperties.FAN_DIR_FACE);
                    if (needAc) setAc(true);
                    if (needRecirc) setRecirc(true);
                }
            }, 220L);
        } else {
            boolean shouldRestore;
            float prevTemp;
            int prevFan;
            int prevDir;
            boolean prevAc;
            boolean prevRecirc;
            synchronized (lock) {
                shouldRestore = maxAcCompositeApplied && maxAcPrevTemp != null;
                prevTemp = maxAcPrevTemp != null ? maxAcPrevTemp : 22.0f;
                prevFan = maxAcPrevFan;
                prevDir = maxAcPrevDir;
                prevAc = maxAcPrevAc;
                prevRecirc = maxAcPrevRecirc;
                maxAcCompositeApplied = false;
            }
            sendInt(ChanganVehicleProperties.HVAC_MAX_AC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, 1,
                    () -> state.maxAcOn = false);
            if (shouldRestore) {
                setClimateTemp(prevTemp);
                setFanSpeed(prevFan);
                setFanDirection(prevDir);
                setAc(prevAc);
                setRecirc(prevRecirc);
            }
        }
    }

    public void setAuto(boolean on) {
        boolean cur;
        synchronized (lock) {
            cur = state.autoOn;
        }
        if (on != cur) {
            sendInt(ChanganVehicleProperties.HVAC_AUTO_ON, ChanganVehicleProperties.AREA_FRONT_ROW, 3,
                    () -> state.autoOn = on);
        }
    }

    public void setRecirc(boolean on) {
        boolean cur;
        synchronized (lock) {
            cur = state.recircOn;
        }
        if (on != cur) {
            sendInt(ChanganVehicleProperties.HVAC_RECIRC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, 3,
                    () -> state.recircOn = on);
        }
    }

    public void setAutoRecirc(boolean on) {
        sendBoolean(ChanganVehicleProperties.HVAC_AUTO_RECIRC_ON, ChanganVehicleProperties.AREA_ALL_HVAC, on,
                () -> state.autoRecircOn = on);
    }

    public void stepFanSpeed(boolean up) {
        int nextTarget;
        synchronized (lock) {
            fanAdjustGeneration++;
            int cur = state.getEffectiveFanSpeed();
            if (!up && cur <= 0) {
                return;
            }
            nextTarget = clamp(cur + (up ? 1 : -1), ChanganVehicleProperties.FAN_SPEED_MIN, ChanganVehicleProperties.FAN_SPEED_MAX);
            state.fanTargetLockUntilMs = System.currentTimeMillis() + 1500L;
            state.fanSpeedTarget = nextTarget;
            state.powerOn = (nextTarget > 0);
        }
        int opcode = up ? ChanganVehicleProperties.FAN_ADJUST_STEP_UP : ChanganVehicleProperties.FAN_ADJUST_STEP_DOWN;
        sendInt(ChanganVehicleProperties.HVAC_FAN_SPEED_ADJUST, ChanganVehicleProperties.AREA_FRONT_ROW, opcode, null);
        scheduleVerifyFanAck(260L);
    }

    public void setFanSpeed(int speed) {
        int clamped = clamp(speed, ChanganVehicleProperties.FAN_SPEED_MIN, ChanganVehicleProperties.FAN_SPEED_MAX);
        if (clamped == 0) {
            setPower(false);
            return;
        }
        final int gen;
        int startAck;
        synchronized (lock) {
            gen = ++fanAdjustGeneration;
            startAck = clamp(state.fanSpeedAck, 0, ChanganVehicleProperties.FAN_SPEED_MAX);
            state.fanSpeedTarget = clamped;
            state.fanTargetLockUntilMs = System.currentTimeMillis() + 2000L;
            state.powerOn = true;
            state.lastEventLog = "Вентилятор -> цель " + clamped + " (сейчас ACK " + startAck + ")";
        }
        notifyAllListeners();

        int delta = clamped - startAck;
        if (delta != 0) {
            runFanStepToTarget(clamped, gen, Math.abs(delta), delta > 0);
        } else {
            sendInt(ChanganVehicleProperties.HVAC_FAN_SPEED_ADJUST, ChanganVehicleProperties.AREA_FRONT_ROW, clamped, null);
            scheduleVerifyFanAck(260L);
        }
    }

    private void runFanStepToTarget(int target, int gen, int remainingSteps, boolean stepUp) {
        if (remainingSteps <= 0) {
            scheduleVerifyFanAck(260L);
            return;
        }
        synchronized (lock) {
            if (gen != fanAdjustGeneration) return;
        }
        int opcode = stepUp ? ChanganVehicleProperties.FAN_ADJUST_STEP_UP : ChanganVehicleProperties.FAN_ADJUST_STEP_DOWN;
        sendInt(ChanganVehicleProperties.HVAC_FAN_SPEED_ADJUST, ChanganVehicleProperties.AREA_FRONT_ROW, opcode, null);
        if (remainingSteps > 1) {
            mainHandler.postDelayed(() -> runFanStepToTarget(target, gen, remainingSteps - 1, stepUp), 105L);
        } else {
            mainHandler.postDelayed(() -> verifyAndCorrectFanTarget(target, gen), 280L);
        }
    }

    private void verifyAndCorrectFanTarget(int target, int gen) {
        ioExecutor.execute(() -> {
            readSingleIntFromHal(ChanganVehicleProperties.HVAC_FAN_SPEED_ACK, ChanganVehicleProperties.AREA_FRONT_ROW);
            int curAck;
            synchronized (lock) {
                if (gen != fanAdjustGeneration) return;
                curAck = state.fanSpeedAck;
            }
            int diff = target - curAck;
            if (diff != 0 && Math.abs(diff) <= ChanganVehicleProperties.FAN_SPEED_MAX) {
                mainHandler.post(() -> {
                    synchronized (lock) {
                        if (gen != fanAdjustGeneration) return;
                    }
                    int opcode = diff > 0
                            ? ChanganVehicleProperties.FAN_ADJUST_STEP_UP
                            : ChanganVehicleProperties.FAN_ADJUST_STEP_DOWN;
                    sendInt(ChanganVehicleProperties.HVAC_FAN_SPEED_ADJUST, ChanganVehicleProperties.AREA_FRONT_ROW, opcode, null);
                    scheduleVerifyFanAck(260L);
                });
            }
        });
    }

    public void setFanDirection(int direction) {
        sendInt(ChanganVehicleProperties.HVAC_FAN_DIRECTION, ChanganVehicleProperties.AREA_FRONT_ROW, direction,
                () -> state.fanDirection = direction);
    }

    public void setClimateTemp(float temp) {
        float clamped = clampTemp(temp);
        int targetArea;
        synchronized (lock) {
            targetArea = singleZoneTempArea;
            tempAdjustLockUntilMs = System.currentTimeMillis() + 700L;
        }
        sendFloat(ChanganVehicleProperties.HVAC_TEMPERATURE_SET, targetArea, clamped,
                () -> state.targetTempSet = clamped);
        scheduleVerifyTemp(targetArea, 260L);
    }

    public void setFrontDefrost(boolean on) {
        sendInt(ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_FRONT, on ? 2 : 1,
                () -> state.frontDefrostOn = on);
    }

    public void setFrontWindshieldHeat(boolean on) {
        final int gen;
        final int primaryArea;
        final int altArea;
        synchronized (lock) {
            gen = ++windshieldWriteGen;
            primaryArea = windshieldHeatArea;
            altArea = (primaryArea == ChanganVehicleProperties.AREA_VEHICLE_GLOBAL)
                    ? ChanganVehicleProperties.AREA_GLOBAL
                    : ChanganVehicleProperties.AREA_VEHICLE_GLOBAL;
        }
        int targetVal = on ? 1 : 2;
        sendInt(
                ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM,
                primaryArea,
                targetVal,
                () -> state.windshieldHeatOn = on
        );
        scheduleVerifyAndRetryWindshield(gen, on, primaryArea, altArea);
    }

    public void setRearDefrost(boolean on) {
        sendInt(ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_REAR, on ? 2 : 1,
                () -> state.rearDefrostOn = on);
    }

    public void setMaxDefrost(boolean on) {
        sendBoolean(ChanganVehicleProperties.HVAC_MAX_DEFROST_ON, ChanganVehicleProperties.AREA_ALL_HVAC, on,
                () -> state.maxDefrostOn = on);
    }

    private void scheduleVerifyFanAck(long delayMs) {
        mainHandler.postDelayed(() -> ioExecutor.execute(() -> {
            readSingleIntFromHal(ChanganVehicleProperties.HVAC_FAN_SPEED_ACK, ChanganVehicleProperties.AREA_FRONT_ROW);
            notifyAllListeners();
        }), delayMs);
    }

    private void scheduleVerifyTemp(int areaId, long delayMs) {
        mainHandler.postDelayed(() -> ioExecutor.execute(() -> {
            Object hvacMgr;
            Object propMgr;
            synchronized (lock) {
                hvacMgr = hvacManagerObj;
                propMgr = propertyManagerObj;
            }
            if (hvacMgr != null) {
                readHvacFloatSafe(hvacMgr, ChanganVehicleProperties.HVAC_TEMPERATURE_SET, areaId, true, true);
            } else if (propMgr != null) {
                readPropSafe(propMgr, ChanganVehicleProperties.HVAC_TEMPERATURE_SET, areaId, true, true);
            }
        }), delayMs);
    }

    private void scheduleVerifyAndRetryWindshield(int gen, boolean targetOn, int primaryArea, int altArea) {
        final int targetVal = targetOn ? 1 : 2;
        mainHandler.postDelayed(() -> ioExecutor.execute(() -> {
            synchronized (lock) {
                if (gen != windshieldWriteGen) return;
            }
            PropReadResult r1 = readIntDetailedSync(ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, primaryArea);
            PropReadResult r2 = readIntDetailedSync(ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, altArea);
            if ((r1.hasAvailableInt() && r1.intVal == targetVal) || (r2.hasAvailableInt() && r2.intVal == targetVal)) {
                int confirmedArea = (r2.hasAvailableInt() && r2.intVal == targetVal) ? altArea : primaryArea;
                synchronized (lock) {
                    if (gen != windshieldWriteGen) return;
                    windshieldHeatArea = confirmedArea;
                    state.windshieldHeatOn = targetOn;
                    state.lastEventLog = "Подогрев лоб.: " + (targetOn ? "ВКЛ" : "ВЫКЛ")
                            + " (подтв. Area " + ChanganVehicleProperties.hex(confirmedArea) + ")";
                }
                notifyAllListeners();
                return;
            }

            // Повтор через CarPropertyManager (напрямую, минуя фильтр CarHvacManager) и альтернативный AreaId
            tryWriteIntDirect(false, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, primaryArea, targetVal);
            tryWriteIntDirect(true, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, altArea, targetVal);
            tryWriteIntDirect(false, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, altArea, targetVal);

            mainHandler.postDelayed(() -> ioExecutor.execute(() -> {
                synchronized (lock) {
                    if (gen != windshieldWriteGen) return;
                }
                PropReadResult f1 = readIntDetailedSync(ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, primaryArea);
                PropReadResult f2 = readIntDetailedSync(ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, altArea);
                PropReadResult best = f1.hasAvailableInt() ? f1 : (f2.hasAvailableInt() ? f2 : (f1.found ? f1 : f2));
                boolean confirmed = (f1.hasAvailableInt() && f1.intVal == targetVal)
                        || (f2.hasAvailableInt() && f2.intVal == targetVal);
                int confirmedArea = (f2.hasAvailableInt() && f2.intVal == targetVal) ? altArea : primaryArea;

                synchronized (lock) {
                    if (gen != windshieldWriteGen) return;
                    if (confirmed) {
                        windshieldHeatArea = confirmedArea;
                        state.windshieldHeatOn = targetOn;
                        state.lastEventLog = "Подогрев лоб.: " + (targetOn ? "ВКЛ" : "ВЫКЛ")
                                + " (подтв. Area " + ChanganVehicleProperties.hex(confirmedArea) + ")";
                    } else {
                        state.windshieldHeatOn = best.hasAvailableInt() && best.intVal == 1;
                        state.lastEventLog = "Подогрев лоб. (0x21403456) не принят ECU: " + best.describe();
                    }
                }
                notifyAllListeners();
            }), 340L);
        }), 280L);
    }

    private void readSingleIntFromHal(int propId, int areaId) {
        Object hvacMgr;
        Object propMgr;
        synchronized (lock) {
            hvacMgr = hvacManagerObj;
            propMgr = propertyManagerObj;
        }
        if (hvacMgr != null) {
            readHvacIntSafe(hvacMgr, propId, areaId, true, false);
        } else if (propMgr != null) {
            readPropSafe(propMgr, propId, areaId, true, false);
        }
    }

    public void setSeatHeat(int areaId, int level) {
        int maxLevel = (areaId == ChanganVehicleProperties.AREA_REAR_LEFT
                || areaId == ChanganVehicleProperties.AREA_REAR_RIGHT) ? 2 : 3;
        int clamped = clamp(level, 0, maxLevel);
        final int gen;
        synchronized (lock) {
            if (areaId == ChanganVehicleProperties.AREA_REAR_LEFT) {
                gen = ++rearLeftWriteGen;
            } else if (areaId == ChanganVehicleProperties.AREA_REAR_RIGHT) {
                gen = ++rearRightWriteGen;
            } else {
                gen = 0;
            }
        }
        sendInt(ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, areaId, clamped, () -> {
            if (areaId == ChanganVehicleProperties.AREA_DRIVER) {
                state.driverSeatHeat = clamped;
            } else if (areaId == ChanganVehicleProperties.AREA_PASSENGER) {
                state.passengerSeatHeat = clamped;
            } else if (areaId == ChanganVehicleProperties.AREA_REAR_LEFT) {
                state.rearLeftSeatHeat = clamped;
            } else if (areaId == ChanganVehicleProperties.AREA_REAR_RIGHT) {
                state.rearRightSeatHeat = clamped;
            }
        });
        if (areaId == ChanganVehicleProperties.AREA_REAR_LEFT || areaId == ChanganVehicleProperties.AREA_REAR_RIGHT) {
            scheduleVerifyAndRetryRearSeat(areaId, clamped, gen);
        } else {
            scheduleVerifySeatHeat(areaId, 260L);
        }
    }

    public void turnOffAllSeats() {
        setSeatHeat(ChanganVehicleProperties.AREA_DRIVER, 0);
        setSeatHeat(ChanganVehicleProperties.AREA_PASSENGER, 0);
        setSeatHeat(ChanganVehicleProperties.AREA_REAR_LEFT, 0);
        setSeatHeat(ChanganVehicleProperties.AREA_REAR_RIGHT, 0);
    }

    private void scheduleVerifySeatHeat(int areaId, long delayMs) {
        mainHandler.postDelayed(() -> ioExecutor.execute(() -> {
            readSingleIntFromHal(ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, areaId);
            notifyAllListeners();
        }), delayMs);
    }

    private void scheduleVerifyAndRetryRearSeat(int areaId, int targetLevel, int gen) {
        final String side = (areaId == ChanganVehicleProperties.AREA_REAR_LEFT) ? "лев." : "прав.";
        mainHandler.postDelayed(() -> ioExecutor.execute(() -> {
            synchronized (lock) {
                int activeGen = (areaId == ChanganVehicleProperties.AREA_REAR_LEFT) ? rearLeftWriteGen : rearRightWriteGen;
                if (gen != activeGen) return;
            }
            PropReadResult r = readIntDetailedSync(ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, areaId);
            if (r.hasAvailableInt() && r.intVal == targetLevel) {
                synchronized (lock) {
                    if (areaId == ChanganVehicleProperties.AREA_REAR_LEFT) {
                        state.rearLeftSeatHeat = targetLevel;
                    } else {
                        state.rearRightSeatHeat = targetLevel;
                    }
                    state.lastEventLog = "Зад. " + side + " сиденье: ур. " + targetLevel + " (подтв.)";
                }
                notifyAllListeners();
                return;
            }

            // Повтор напрямую через CarPropertyManager
            tryWriteIntDirect(false, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, areaId, targetLevel);

            mainHandler.postDelayed(() -> ioExecutor.execute(() -> {
                synchronized (lock) {
                    int activeGen = (areaId == ChanganVehicleProperties.AREA_REAR_LEFT) ? rearLeftWriteGen : rearRightWriteGen;
                    if (gen != activeGen) return;
                }
                PropReadResult finalRes = readIntDetailedSync(ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, areaId);
                synchronized (lock) {
                    int activeGen = (areaId == ChanganVehicleProperties.AREA_REAR_LEFT) ? rearLeftWriteGen : rearRightWriteGen;
                    if (gen != activeGen) return;
                    if (finalRes.hasAvailableInt() && finalRes.intVal == targetLevel) {
                        if (areaId == ChanganVehicleProperties.AREA_REAR_LEFT) {
                            state.rearLeftSeatHeat = targetLevel;
                        } else {
                            state.rearRightSeatHeat = targetLevel;
                        }
                        state.lastEventLog = "Зад. " + side + " сиденье: ур. " + targetLevel + " (подтв. Prop)";
                    } else {
                        int actual = finalRes.hasAvailableInt() ? clamp(finalRes.intVal, 0, 2) : 0;
                        if (areaId == ChanganVehicleProperties.AREA_REAR_LEFT) {
                            state.rearLeftSeatHeat = actual;
                        } else {
                            state.rearRightSeatHeat = actual;
                        }
                        state.lastEventLog = "Зад. " + side + " [Area " + areaId + "] не принят ECU: " + finalRes.describe();
                    }
                }
                notifyAllListeners();
            }), 320L);
        }), 280L);
    }

    public void setSeatVent(int areaId, int level) {
        int clamped = clamp(level, 0, 3);
        sendInt(ChanganVehicleProperties.HVAC_SEAT_VENTILATION, areaId, clamped, () -> {
            if (areaId == ChanganVehicleProperties.AREA_DRIVER) {
                state.driverSeatVent = clamped;
            } else if (areaId == ChanganVehicleProperties.AREA_PASSENGER) {
                state.passengerSeatVent = clamped;
            }
        });
    }

    public void setSteeringWheelHeat(int level) {
        int clamped = clamp(level, -2, 2);
        sendInt(ChanganVehicleProperties.HVAC_STEERING_WHEEL_HEAT, ChanganVehicleProperties.AREA_GLOBAL, clamped,
                () -> state.steeringWheelHeat = clamped);
    }

    public void setIonizer(boolean on) {
        boolean cur;
        synchronized (lock) {
            cur = state.ionizerOn;
        }
        if (on != cur) {
            sendInt(ChanganVehicleProperties.HVAC_ION_GENERATOR_ON, ChanganVehicleProperties.AREA_VEHICLE_GLOBAL, 3,
                    () -> state.ionizerOn = on);
        }
    }

    public void setAutoDefog(boolean on) {
        sendInt(ChanganVehicleProperties.HVAC_AUTO_DEFOG_SWITCH, ChanganVehicleProperties.AREA_VEHICLE_GLOBAL, on ? 2 : 1,
                () -> state.autoDefogOn = on);
    }

    private void sendInt(int propId, int areaId, int value, Runnable optimisticUpdate) {
        synchronized (lock) {
            if (optimisticUpdate != null) optimisticUpdate.run();
            state.lastEventLog = "Отправка " + ChanganVehicleProperties.hex(propId)
                    + " [Area " + ChanganVehicleProperties.hex(areaId) + "] = " + value;
        }
        notifyAllListeners();

        ioExecutor.execute(() -> {
            Object hvacMgr;
            Method hvacSet;
            Object propMgr;
            Method propSet;
            boolean sessionActive;
            synchronized (lock) {
                hvacMgr = hvacManagerObj;
                hvacSet = mHvacSetInt;
                propMgr = propertyManagerObj;
                propSet = mPropSetIntProperty;
                sessionActive = (hvacMgr != null || propMgr != null) && state.canSensorsActive;
            }

            Throwable primaryError = null;
            if (hvacMgr != null && hvacSet != null) {
                try {
                    invokeUnwrapped(hvacSet, hvacMgr, propId, areaId, value);
                    return;
                } catch (Throwable t) {
                    primaryError = unwrapCause(t);
                    if (areaId == ChanganVehicleProperties.AREA_VEHICLE_GLOBAL) {
                        try {
                            invokeUnwrapped(hvacSet, hvacMgr, propId, ChanganVehicleProperties.AREA_GLOBAL, value);
                            return;
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }

            if (propMgr != null && propSet != null) {
                try {
                    invokeUnwrapped(propSet, propMgr, propId, areaId, value);
                    return;
                } catch (Throwable t2) {
                    Throwable cause2 = unwrapCause(t2);
                    if (areaId == ChanganVehicleProperties.AREA_VEHICLE_GLOBAL) {
                        try {
                            invokeUnwrapped(propSet, propMgr, propId, ChanganVehicleProperties.AREA_GLOBAL, value);
                            return;
                        } catch (Throwable ignored) {
                        }
                    }
                    if (primaryError == null) {
                        primaryError = cause2;
                    }
                }
            }

            if (primaryError instanceof SecurityException) {
                if (!sessionActive) {
                    handleSecurityException("setIntProperty " + ChanganVehicleProperties.hex(propId), (SecurityException) primaryError);
                } else {
                    recordWriteError(propId, areaId, primaryError);
                }
            } else if (primaryError != null) {
                recordWriteError(propId, areaId, primaryError);
            }
        });
    }

    private void tryWriteIntDirect(boolean useHvac, int propId, int areaId, int value) {
        Object mgr;
        Method setter;
        synchronized (lock) {
            if (useHvac) {
                mgr = hvacManagerObj;
                setter = mHvacSetInt;
            } else {
                mgr = propertyManagerObj;
                setter = mPropSetIntProperty;
            }
        }
        if (mgr == null || setter == null) return;
        try {
            invokeUnwrapped(setter, mgr, propId, areaId, value);
        } catch (Throwable ignored) {
        }
    }

    private PropReadResult readIntDetailedSync(int propId, int areaId) {
        Object propMgr;
        Object hvacMgr;
        synchronized (lock) {
            propMgr = propertyManagerObj;
            hvacMgr = hvacManagerObj;
        }
        if (propMgr != null && mPropGetProperty != null) {
            try {
                Object val = invokeUnwrapped(mPropGetProperty, propMgr, propId, areaId);
                if (val != null) {
                    int status = ((Number) mValGetStatus.invoke(val)).intValue();
                    Object raw = mValGetValue.invoke(val);
                    Integer intVal = (raw instanceof Number) ? ((Number) raw).intValue() : null;
                    return new PropReadResult(true, status, intVal, null);
                }
            } catch (Throwable t) {
                Throwable cause = unwrapCause(t);
                if (hvacMgr == null || mHvacGetInt == null) {
                    return new PropReadResult(false, -1, null, safeMsg(cause));
                }
            }
        }
        if (hvacMgr != null && mHvacGetInt != null) {
            try {
                Object raw = invokeUnwrapped(mHvacGetInt, hvacMgr, propId, areaId);
                if (raw instanceof Number) {
                    return new PropReadResult(true, STATUS_AVAILABLE, ((Number) raw).intValue(), null);
                }
            } catch (Throwable t) {
                return new PropReadResult(false, -1, null, safeMsg(unwrapCause(t)));
            }
        }
        return new PropReadResult(false, -1, null, "null");
    }

    private static final class PropReadResult {
        final boolean found;
        final int status;
        final Integer intVal;
        final String error;

        PropReadResult(boolean found, int status, Integer intVal, String error) {
            this.found = found;
            this.status = status;
            this.intVal = intVal;
            this.error = error;
        }

        boolean hasAvailableInt() {
            return found && status == STATUS_AVAILABLE && intVal != null;
        }

        String describe() {
            if (error != null && !error.isEmpty()) return error;
            if (!found) return "нет ответа";
            return "val=" + (intVal != null ? intVal : "null") + ", sts=" + status;
        }
    }

    private void sendFloat(int propId, int areaId, float value, Runnable optimisticUpdate) {
        synchronized (lock) {
            if (optimisticUpdate != null) optimisticUpdate.run();
            state.lastEventLog = "Отправка " + ChanganVehicleProperties.hex(propId)
                    + " [Area " + ChanganVehicleProperties.hex(areaId) + "] = " + value;
        }
        notifyAllListeners();

        ioExecutor.execute(() -> {
            Object mgr;
            Method setter;
            synchronized (lock) {
                if (hvacManagerObj != null && mHvacSetFloat != null) {
                    mgr = hvacManagerObj;
                    setter = mHvacSetFloat;
                } else {
                    mgr = propertyManagerObj;
                    setter = mPropSetFloatProperty;
                }
            }
            if (mgr == null || setter == null) return;
            try {
                invokeUnwrapped(setter, mgr, propId, areaId, value);
            } catch (Throwable t) {
                Throwable cause = unwrapCause(t);
                if (cause instanceof SecurityException) {
                    handleSecurityException("setFloatProperty " + ChanganVehicleProperties.hex(propId), (SecurityException) cause);
                    return;
                }
                if (propId == ChanganVehicleProperties.HVAC_TEMPERATURE_SET
                        && areaId != ChanganVehicleProperties.AREA_DRIVER) {
                    try {
                        invokeUnwrapped(setter, mgr, propId, ChanganVehicleProperties.AREA_DRIVER, value);
                        synchronized (lock) {
                            singleZoneTempArea = ChanganVehicleProperties.AREA_DRIVER;
                        }
                        return;
                    } catch (Throwable ignored) {
                    }
                }
                recordWriteError(propId, areaId, cause);
            }
        });
    }

    private void sendBoolean(int propId, int areaId, boolean value, Runnable optimisticUpdate) {
        synchronized (lock) {
            if (optimisticUpdate != null) optimisticUpdate.run();
            state.lastEventLog = "Отправка " + ChanganVehicleProperties.hex(propId)
                    + " [Area " + ChanganVehicleProperties.hex(areaId) + "] = " + value;
        }
        notifyAllListeners();

        ioExecutor.execute(() -> {
            Object mgr;
            Method setterBool;
            Method setterInt;
            synchronized (lock) {
                if (hvacManagerObj != null) {
                    mgr = hvacManagerObj;
                    setterBool = mHvacSetBoolean;
                    setterInt = mHvacSetInt;
                } else {
                    mgr = propertyManagerObj;
                    setterBool = mPropSetBooleanProperty;
                    setterInt = mPropSetIntProperty;
                }
            }
            if (mgr == null) return;
            try {
                if (setterBool != null) {
                    invokeUnwrapped(setterBool, mgr, propId, areaId, value);
                } else if (setterInt != null) {
                    invokeUnwrapped(setterInt, mgr, propId, areaId, value ? 1 : 0);
                }
            } catch (Throwable t) {
                Throwable cause = unwrapCause(t);
                if (cause instanceof SecurityException) {
                    handleSecurityException("setBooleanProperty " + ChanganVehicleProperties.hex(propId), (SecurityException) cause);
                    return;
                }
                if (setterInt != null && setterBool != null) {
                    try {
                        invokeUnwrapped(setterInt, mgr, propId, areaId, value ? 1 : 0);
                        return;
                    } catch (Throwable ignored) {
                    }
                }
                recordWriteError(propId, areaId, cause);
            }
        });
    }

    private void recordErrorEvent(String source, int propId, int zone) {
        String msg = source + " onErrorEvent "
                + ChanganVehicleProperties.hex(propId)
                + " (Area " + ChanganVehicleProperties.hex(zone) + ")";
        synchronized (lock) {
            state.lastEventLog = msg;
        }
        notifyAllListeners();
    }

    private void handleSecurityException(String where, SecurityException se) {
        Log.e(TAG, "SecurityException at " + where, se);
        updateConnection(
                ClimateState.ConnectionStatus.SECURITY_ERROR,
                "Нет привилегированных прав CarService (SecurityException)",
                where + ": " + safeMsg(se)
        );
    }

    private void recordWriteError(int propId, int areaId, Throwable t) {
        String msg = "Ошибка записи " + ChanganVehicleProperties.hex(propId)
                + " (Area " + ChanganVehicleProperties.hex(areaId) + "): " + safeMsg(t);
        Log.w(TAG, msg, t);
        synchronized (lock) {
            state.lastEventLog = msg;
        }
        notifyAllListeners();
    }

    private void updateConnection(ClimateState.ConnectionStatus status, String message, String log) {
        synchronized (lock) {
            state.connectionStatus = status;
            state.statusMessage = message;
            state.lastEventLog = log;
        }
        notifyAllListeners();
    }

    private void notifyAllListeners() {
        ClimateState snapshot = getCurrentState();
        mainHandler.post(() -> {
            for (Listener listener : listeners) {
                listener.onClimateStateChanged(snapshot);
            }
        });
    }

    private void notifyListener(Listener listener) {
        if (listener == null) return;
        ClimateState snapshot = getCurrentState();
        mainHandler.post(() -> listener.onClimateStateChanged(snapshot));
    }

    public static boolean openStockClimateDeepLink(Context context) {
        try {
            Intent deepLink = new Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse(ChanganVehicleProperties.DEEP_LINK_STOCK_CLIMATE)
            );
            deepLink.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(deepLink);
            return true;
        } catch (Throwable ignored) {
        }
        try {
            Intent fallback = context.getPackageManager()
                    .getLaunchIntentForPackage(ChanganVehicleProperties.PKG_STOCK_CLIMATE);
            if (fallback == null && !ChanganVehicleProperties.PKG_FALLBACK_CLIMATE.equals(context.getPackageName())) {
                fallback = context.getPackageManager()
                        .getLaunchIntentForPackage(ChanganVehicleProperties.PKG_FALLBACK_CLIMATE);
            }
            if (fallback != null) {
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(fallback);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void safeInvoke(Method m, Object target, Object... args) {
        if (m == null || target == null) return;
        try {
            m.invoke(target, args);
        } catch (Throwable ignored) {
        }
    }

    private static Object invokeUnwrapped(Method m, Object target, Object... args) throws Throwable {
        try {
            return m.invoke(target, args);
        } catch (InvocationTargetException ite) {
            throw ite.getCause() != null ? ite.getCause() : ite;
        }
    }

    private static Throwable unwrapCause(Throwable t) {
        if (t instanceof InvocationTargetException && t.getCause() != null) {
            return t.getCause();
        }
        return t;
    }

    private static Method findMethodOrNull(Class<?> cls, String name, Class<?>... params) {
        try {
            return cls.getMethod(name, params);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Class<?> findInterfaceOrNull(String className) {
        try {
            Class<?> c = Class.forName(className);
            return c.isInterface() ? c : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Float parseValidAmbientFloat(Object raw) {
        if (!(raw instanceof Number)) return null;
        float val = ((Number) raw).floatValue();
        if (Math.round(val) == ChanganVehicleProperties.INVALID_TEMP_SENTINEL || val < -50.0f || val > 65.0f) {
            return null;
        }
        return Math.round(val * 2.0f) / 2.0f;
    }

    private static Integer parseValidAirQuality(Object raw) {
        if (!(raw instanceof Number)) return null;
        int val = ((Number) raw).intValue();
        if (val == ChanganVehicleProperties.INVALID_TEMP_SENTINEL || val < 0) {
            return null;
        }
        return val;
    }

    private static Float parseValidSetTemp(Object raw) {
        if (!(raw instanceof Number)) return null;
        float val = ((Number) raw).floatValue();
        if (Math.round(val) == ChanganVehicleProperties.INVALID_TEMP_SENTINEL || val < 10.0f || val > 40.0f) {
            return null;
        }
        return Math.round(val * 2.0f) / 2.0f;
    }

    private static int asInt(Object raw, int fallback) {
        if (raw instanceof Number) return ((Number) raw).intValue();
        if (raw instanceof Boolean) return ((Boolean) raw) ? 1 : 0;
        return fallback;
    }

    private static int asVoltageRawInt(Object raw) {
        if (raw instanceof Float || raw instanceof Double) {
            float fv = ((Number) raw).floatValue();
            if (fv >= 7.5f && fv <= 32.0f) {
                return Math.round(fv * 10.0f);
            }
            return Math.round(fv);
        }
        if (raw instanceof Number) {
            return ((Number) raw).intValue();
        }
        return -1;
    }

    private static boolean asBoolean(Object raw, boolean fallback) {
        if (raw instanceof Boolean) return (Boolean) raw;
        if (raw instanceof Number) return ((Number) raw).intValue() != 0;
        return fallback;
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    private static float clampTemp(float temp) {
        float rounded = Math.round(temp * 2.0f) / 2.0f;
        return Math.max(ChanganVehicleProperties.TEMP_MIN_C, Math.min(ChanganVehicleProperties.TEMP_MAX_C, rounded));
    }

    private static String safeMsg(Throwable t) {
        return t != null && t.getMessage() != null ? t.getMessage() : (t != null ? t.getClass().getSimpleName() : "unknown");
    }
}
