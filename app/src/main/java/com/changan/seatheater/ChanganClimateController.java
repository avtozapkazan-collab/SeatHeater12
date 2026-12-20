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
    private int fanAdjustGeneration = 0;
    private long tempAdjustLockUntilMs = 0L;

    // Порог температуры в салоне (единый для водителя и пассажира)
    public static final String PREF_CABIN_TEMP_THRESHOLD = "cabin_temp_threshold";
    public static final int DEFAULT_CABIN_THRESHOLD_C = 20;

    // Автоподогрев водителя при старте приложения (строго один раз за процесс/сессию)
    private static volatile boolean driverAutoHeatSessionDone = false;
    private static volatile boolean driverAutoHeatTriggeredThisSession = false;
    private String diagDriverAutoHeat = "ожидание температуры салона...";

    // Автоподогрев пассажира по передней правой двери (0x16400b00, areaId = 4: 2 = открыта, 1 = закрыта)
    private static final long PASSENGER_DOOR_HOLD_MS = 6000L;
    private long doorClosedAtMs = 0L;
    private boolean passengerAutoHeatDoneThisTrip = false;
    private String diagPassengerDoor = "ожидание двери (0x16400b00, зона 4)...";
    private String diagEngineStatus = "ожидание опроса...";
    private volatile boolean engineStatusInHalConfig = false;
    private volatile boolean doorPosInHalConfig = false;
    private final Runnable passengerAutoHeatCheckRunnable = this::verifyPassengerDoorAutoHeat;

    // Подтверждённые AreaId и типы из CarPropertyConfig
    private volatile int windshieldHeatArea = ChanganVehicleProperties.AREA_VEHICLE_GLOBAL;
    private volatile Class<?> windshieldHeatValueType = Integer.class;
    private volatile int[] windshieldHeatConfigAreas = new int[0];
    private volatile boolean propManagerConfigInspected = false;
    private int windshieldWriteGen = 0;
    private int frontDefrostWriteGen = 0;
    private Integer frontDefrostPrevFanDir = null;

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
                doorClosedAtMs = 0L;
                propManagerConfigInspected = false;
                engineStatusInHalConfig = false;
                doorPosInHalConfig = false;
                diagEngineStatus = "нет связи с CarService";
                diagPassengerDoor = "нет связи с CarService";
                state.engineStatus = null;
                state.engineStatusDiag = "";
                state.passengerDoorPos = null;
                state.passengerDoorCycleArmed = false;
                state.passengerDoorDiag = "";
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
            doorClosedAtMs = 0L;
            diagEngineStatus = "отключён";
            diagPassengerDoor = "отключён";
            state.engineStatus = null;
            state.engineStatusDiag = "";
            state.passengerDoorPos = null;
            state.passengerDoorCycleArmed = false;
            state.passengerDoorDiag = "";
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
            // Статус двигателя / зарядка от генератора (0x21400fa3 = 557846435)
            try {
                invokeUnwrapped(mSensorRegisterListener, sensorMgr, sensorListenerProxy,
                        ChanganVehicleProperties.DRIVE_ENGINE_STATUS, 1);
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
        Method mGetPropType = null;
        for (Object cfg : configs) {
            if (cfg == null) continue;
            try {
                if (mGetPropId == null) {
                    mGetPropId = cfg.getClass().getMethod("getPropertyId");
                    mGetAreaIds = cfg.getClass().getMethod("getAreaIds");
                    try {
                        mGetPropType = cfg.getClass().getMethod("getPropertyType");
                    } catch (Throwable ignored) {
                    }
                }
                int propId = ((Number) mGetPropId.invoke(cfg)).intValue();
                int[] areas = (int[]) mGetAreaIds.invoke(cfg);
                if (propId == ChanganVehicleProperties.HVAC_TEMPERATURE_SET) {
                    chooseBestTempArea(areas);
                } else if (propId == ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM) {
                    if (mGetPropType != null) {
                        try {
                            Object typeObj = mGetPropType.invoke(cfg);
                            if (typeObj instanceof Class<?>) {
                                Class<?> cls = (Class<?>) typeObj;
                                windshieldHeatValueType = (cls == Boolean.class || cls == boolean.class)
                                        ? Boolean.class
                                        : Integer.class;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    if (areas != null && areas.length > 0) {
                        windshieldHeatConfigAreas = areas.clone();
                        int chosen = areas[0];
                        for (int a : areas) {
                            if (a == ChanganVehicleProperties.AREA_VEHICLE_GLOBAL) {
                                chosen = a;
                                break;
                            }
                            if (a == ChanganVehicleProperties.AREA_GLOBAL || a == ChanganVehicleProperties.AREA_CABIN) {
                                chosen = a;
                            }
                        }
                        windshieldHeatArea = chosen;
                    }
                } else if (propId == ChanganVehicleProperties.DRIVE_ENGINE_STATUS) {
                    engineStatusInHalConfig = true;
                } else if (propId == ChanganVehicleProperties.DOOR_POS) {
                    doorPosInHalConfig = true;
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
            boolean needCabinTemp;
            synchronized (lock) {
                hvacMgr = hvacManagerObj;
                propMgr = propertyManagerObj;
                sensorMgr = sensorManagerObj;
                needCabinTemp = (state.cabinTemp == null);
            }
            if (needCabinTemp) {
                if (hvacMgr != null) {
                    readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_IN_OUT_TEMP, ChanganVehicleProperties.AREA_CABIN, true, false);
                } else if (propMgr != null && mPropGetProperty != null) {
                    readPropSafe(propMgr, ChanganVehicleProperties.HVAC_IN_OUT_TEMP, ChanganVehicleProperties.AREA_CABIN, true, false);
                }
            }
            if (sensorMgr != null && mSensorGetLatestEvent != null) {
                readLatestSensorSafe(sensorMgr, ChanganVehicleProperties.ID_OUTSIDE_AIR_TEMP);
                readLatestSensorSafe(sensorMgr, 12);
                readLatestSensorSafe(sensorMgr, ChanganVehicleProperties.DRIVE_ENGINE_STATUS);
            }
            if (propMgr != null) {
                readExtraSensorsFromPropertyManager(propMgr);
            }
            synchronized (lock) {
                evaluateDriverAutoHeatLocked();
                evaluatePassengerDoorAutoHeatLocked();
            }
            notifyAllListeners();
        });
    }

    public void reevaluateAutoHeat() {
        synchronized (lock) {
            evaluateDriverAutoHeatLocked();
            evaluatePassengerDoorAutoHeatLocked();
        }
        notifyAllListeners();
    }

    public void reevaluatePassengerAutoHeat() {
        reevaluateAutoHeat();
    }

    /**
     * Вызывается из FloatingSeatService для общей защиты от повторного срабатывания.
     * Возвращает true, если автоподогрев водителя был выполнен в этой сессии (или уже завершён).
     */
    public boolean tryRunDriverAutoHeatOnce() {
        boolean handled;
        synchronized (lock) {
            evaluateDriverAutoHeatLocked();
            handled = driverAutoHeatSessionDone;
        }
        notifyAllListeners();
        return handled;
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
            readLatestSensorSafe(sensorMgr, ChanganVehicleProperties.DRIVE_ENGINE_STATUS);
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
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_AUTO_ON, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_RECIRC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_FAN_SPEED_ACK, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_FAN_DIRECTION, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);

            readHvacFloatSafe(hvacMgr, ChanganVehicleProperties.HVAC_TEMPERATURE_SET, tempArea, true, false);
            if (tempArea != ChanganVehicleProperties.AREA_DRIVER) {
                readHvacFloatSafe(hvacMgr, ChanganVehicleProperties.HVAC_TEMPERATURE_SET, ChanganVehicleProperties.AREA_DRIVER, true, false);
            }

            int[] wshAreas = getWindshieldCandidateAreas();
            boolean wshRead = false;
            boolean preferBool = (windshieldHeatValueType == Boolean.class);
            for (int area : wshAreas) {
                if (preferBool) {
                    readHvacBooleanSafe(hvacMgr, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, area, true, false);
                    wshRead = true;
                    break;
                } else if (readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, area, true, false)) {
                    wshRead = true;
                    break;
                }
            }
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_FRONT, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_REAR, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_DRIVER, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_PASSENGER, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_SEAT_VENTILATION, ChanganVehicleProperties.AREA_DRIVER, true, false);
            readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_SEAT_VENTILATION, ChanganVehicleProperties.AREA_PASSENGER, true, false);
            boolean wheelRead = readHvacIntSafe(hvacMgr, ChanganVehicleProperties.HVAC_STEERING_WHEEL_HEAT,
                    ChanganVehicleProperties.AREA_GLOBAL, true, false);

            if (propMgr != null && mPropGetProperty != null) {
                if (!wshRead) {
                    for (int area : wshAreas) {
                        if (readPropSafe(propMgr, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, area, true, false)) {
                            break;
                        }
                    }
                }
                if (!wheelRead) {
                    readPropSafe(propMgr, ChanganVehicleProperties.STEERING_WHEEL_HEAT_SET,
                            ChanganVehicleProperties.AREA_GLOBAL, true, false);
                }
            }

            readExtraSensorsFromPropertyManager(propMgr);
            synchronized (lock) {
                evaluateDriverAutoHeatLocked();
                evaluatePassengerDoorAutoHeatLocked();
            }
            notifyAllListeners();
            return;
        }

        if (propMgr == null || mPropGetProperty == null) {
            synchronized (lock) {
                evaluateDriverAutoHeatLocked();
            }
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
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_AUTO_ON, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_RECIRC_ON, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_FAN_SPEED_ACK, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_FAN_DIRECTION, ChanganVehicleProperties.AREA_FRONT_ROW, true, false);

        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_TEMPERATURE_SET, tempArea, true, false);
        if (tempArea != ChanganVehicleProperties.AREA_DRIVER) {
            readPropSafe(propMgr, ChanganVehicleProperties.HVAC_TEMPERATURE_SET, ChanganVehicleProperties.AREA_DRIVER, true, false);
        }

        for (int area : getWindshieldCandidateAreas()) {
            if (readPropSafe(propMgr, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, area, true, false)) {
                break;
            }
        }
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_FRONT, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_REAR, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_DRIVER, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, ChanganVehicleProperties.AREA_PASSENGER, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_SEAT_VENTILATION, ChanganVehicleProperties.AREA_DRIVER, true, false);
        readPropSafe(propMgr, ChanganVehicleProperties.HVAC_SEAT_VENTILATION, ChanganVehicleProperties.AREA_PASSENGER, true, false);
        if (!readPropSafe(propMgr, ChanganVehicleProperties.HVAC_STEERING_WHEEL_HEAT, ChanganVehicleProperties.AREA_GLOBAL, true, false)) {
            readPropSafe(propMgr, ChanganVehicleProperties.STEERING_WHEEL_HEAT_SET, ChanganVehicleProperties.AREA_GLOBAL, true, false);
        }

        readExtraSensorsFromPropertyManager(propMgr);
        synchronized (lock) {
            evaluateDriverAutoHeatLocked();
            evaluatePassengerDoorAutoHeatLocked();
        }
        notifyAllListeners();
    }

    private void readExtraSensorsFromPropertyManager(Object propMgr) {
        if (propMgr == null || mPropGetProperty == null) {
            synchronized (lock) {
                diagEngineStatus = "нет CarPropertyManager";
                diagPassengerDoor = "нет CarPropertyManager";
                state.engineStatusDiag = diagEngineStatus;
                evaluateDriverAutoHeatLocked();
                evaluatePassengerDoorAutoHeatLocked();
            }
            return;
        }
        readEngineStatusFromPropertyManager(propMgr);
        readPassengerDoorFromPropertyManager(propMgr);
        synchronized (lock) {
            evaluateDriverAutoHeatLocked();
            evaluatePassengerDoorAutoHeatLocked();
        }
    }

    private void readEngineStatusFromPropertyManager(Object propMgr) {
        String lastErr = null;
        try {
            Object val = invokeUnwrapped(mPropGetProperty, propMgr,
                    ChanganVehicleProperties.DRIVE_ENGINE_STATUS, ChanganVehicleProperties.AREA_GLOBAL);
            if (val != null) {
                int status = ((Number) mValGetStatus.invoke(val)).intValue();
                Object raw = mValGetValue.invoke(val);
                if (status == STATUS_AVAILABLE && raw != null) {
                    int eng = asInt(raw, -1);
                    synchronized (lock) {
                        handleEngineStatusValueLocked(eng, "CarProperty");
                    }
                    return;
                }
                lastErr = "sts=" + status + (raw != null ? "/val=" + raw : "");
            } else {
                lastErr = "null";
            }
        } catch (Throwable t) {
            Throwable cause = unwrapCause(t);
            if (cause instanceof SecurityException) {
                lastErr = "нет прав (Security)";
            } else if (cause instanceof IllegalArgumentException) {
                lastErr = "не поддерживается HAL";
            } else {
                lastErr = safeMsg(cause);
            }
        }

        // Резервная попытка через CarSensorManager (557846435)
        Object sensorMgr;
        synchronized (lock) {
            sensorMgr = sensorManagerObj;
        }
        if (sensorMgr != null && mSensorGetLatestEvent != null) {
            try {
                Object evt = invokeUnwrapped(mSensorGetLatestEvent, sensorMgr,
                        ChanganVehicleProperties.DRIVE_ENGINE_STATUS);
                if (evt != null && fSensorIntValues != null) {
                    int[] ints = (int[]) fSensorIntValues.get(evt);
                    if (ints != null && ints.length > 0) {
                        synchronized (lock) {
                            handleEngineStatusValueLocked(ints[0], "CarSensor");
                        }
                        return;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        synchronized (lock) {
            if (propManagerConfigInspected && !engineStatusInHalConfig && state.engineStatus == null) {
                diagEngineStatus = "0x21400fa3 нет в HAL";
            } else {
                diagEngineStatus = lastErr != null ? lastErr : "нет ответа";
            }
            state.engineStatusDiag = diagEngineStatus;
        }
    }

    private void readPassengerDoorFromPropertyManager(Object propMgr) {
        String lastErr = null;
        try {
            Object val = invokeUnwrapped(mPropGetProperty, propMgr,
                    ChanganVehicleProperties.DOOR_POS, ChanganVehicleProperties.AREA_DOOR_PASSENGER);
            if (val != null) {
                int status = ((Number) mValGetStatus.invoke(val)).intValue();
                Object raw = mValGetValue.invoke(val);
                if (status == STATUS_AVAILABLE && raw != null) {
                    int doorPos = asInt(raw, -1);
                    synchronized (lock) {
                        handlePassengerDoorValueLocked(doorPos);
                    }
                    return;
                }
                lastErr = "sts=" + status + (raw != null ? "/val=" + raw : "");
            } else {
                lastErr = "null";
            }
        } catch (Throwable t) {
            Throwable cause = unwrapCause(t);
            if (cause instanceof SecurityException) {
                lastErr = "нет прав (Security)";
            } else if (cause instanceof IllegalArgumentException) {
                lastErr = "не поддерживается HAL";
            } else {
                lastErr = safeMsg(cause);
            }
        }

        synchronized (lock) {
            if (propManagerConfigInspected && !doorPosInHalConfig && state.passengerDoorPos == null) {
                diagPassengerDoor = "0x16400b00 нет в HAL";
            } else if (state.passengerDoorPos == null) {
                diagPassengerDoor = lastErr != null ? lastErr : "нет ответа";
            }
        }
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
            if (type == ChanganVehicleProperties.DRIVE_ENGINE_STATUS) {
                if (fSensorIntValues != null) {
                    int[] ints = (int[]) fSensorIntValues.get(sensorEvent);
                    if (ints != null && ints.length > 0) {
                        synchronized (lock) {
                            handleEngineStatusValueLocked(ints[0], "CarSensor");
                            evaluatePassengerDoorAutoHeatLocked();
                        }
                        notifyAllListeners();
                    }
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
                    evaluatePassengerDoorAutoHeatLocked();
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
                    evaluateDriverAutoHeatLocked();
                    evaluatePassengerDoorAutoHeatLocked();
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
                        evaluatePassengerDoorAutoHeatLocked();
                    }
                    break;
                }
                case ChanganVehicleProperties.DRIVE_ENGINE_STATUS: {
                    if (isAvailable && raw != null) {
                        handleEngineStatusValueLocked(asInt(raw, -1), "HAL");
                        evaluatePassengerDoorAutoHeatLocked();
                    }
                    break;
                }
                case ChanganVehicleProperties.DOOR_POS: {
                    if (isAvailable && raw != null && areaId == ChanganVehicleProperties.AREA_DOOR_PASSENGER) {
                        handlePassengerDoorValueLocked(asInt(raw, -1));
                        evaluatePassengerDoorAutoHeatLocked();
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
                case ChanganVehicleProperties.HVAC_AUTO_ON:
                    if (isAvailable) state.autoOn = (asInt(raw, 0) == 2);
                    break;
                case ChanganVehicleProperties.HVAC_RECIRC_ON:
                    // В Changan: 0 = внутренняя рециркуляция ВКЛ, 1 = забор снаружи
                    if (isAvailable) state.recircOn = (asInt(raw, 1) == 0);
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
                    // Обдув лоб. (area 1): Int 2 = ВКЛ / 1 = ВЫКЛ
                    // Заднее стекло и зеркала (area 2): ИНВЕРТИРОВАНО — Int 1 = ВКЛ / 2 = ВЫКЛ
                    if (isAvailable) {
                        if (areaId == ChanganVehicleProperties.AREA_WINDSHIELD_FRONT) {
                            state.frontDefrostOn = (raw instanceof Boolean)
                                    ? Boolean.TRUE.equals(raw)
                                    : (asInt(raw, 1) == 2);
                        } else if (areaId == ChanganVehicleProperties.AREA_WINDSHIELD_REAR) {
                            state.rearDefrostOn = (raw instanceof Boolean)
                                    ? !Boolean.TRUE.equals(raw)
                                    : (asInt(raw, 2) == 1);
                        }
                    }
                    break;
                case ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM:
                    // Подогрев лобового (нити): 0x21403456, areaId = 0x1000000 / 0x0 / 0x1
                    // Boolean (true=ВКЛ) или Int (1=ВКЛ / 2=ВЫКЛ)
                    if (isAvailable) {
                        if (raw instanceof Boolean) {
                            windshieldHeatValueType = Boolean.class;
                            state.windshieldHeatOn = Boolean.TRUE.equals(raw);
                        } else {
                            state.windshieldHeatOn = (asInt(raw, 2) == 1);
                        }
                    }
                    break;
                case ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE:
                    if (isAvailable) {
                        int rawLvl = asInt(raw, 0);
                        if (areaId == ChanganVehicleProperties.AREA_DRIVER) {
                            state.driverSeatHeat = clamp(rawLvl, 0, 3);
                        } else if (areaId == ChanganVehicleProperties.AREA_PASSENGER) {
                            state.passengerSeatHeat = clamp(rawLvl, 0, 3);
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
                case ChanganVehicleProperties.STEERING_WHEEL_HEAT_SET:
                    if (isAvailable) state.steeringWheelHeat = clamp(asInt(raw, 0), -2, 2);
                    break;
                default:
                    break;
            }
        }
        if (notify) {
            notifyAllListeners();
        }
    }

    private void handleEngineStatusValueLocked(int engVal, String source) {
        if (engVal < 0) return;
        state.engineStatus = engVal;
        diagEngineStatus = source + ": val=" + engVal + (engVal == ChanganVehicleProperties.ENGINE_STATUS_RUNNING
                ? " (Генератор ВКЛ)"
                : " (Заглушен)");
        state.engineStatusDiag = diagEngineStatus;
    }

    private void handlePassengerDoorValueLocked(int doorPos) {
        if (doorPos < 0) return;
        Integer prev = state.passengerDoorPos;
        state.passengerDoorPos = doorPos;

        if (doorPos == ChanganVehicleProperties.DOOR_STATUS_OPEN) {
            state.passengerDoorCycleArmed = true;
            doorClosedAtMs = 0L;
            mainHandler.removeCallbacks(passengerAutoHeatCheckRunnable);
            diagPassengerDoor = "открыта (2) — ждём закрытия";
        } else if (doorPos == ChanganVehicleProperties.DOOR_STATUS_CLOSED) {
            boolean justClosed = (prev != null && prev == ChanganVehicleProperties.DOOR_STATUS_OPEN);
            if ((justClosed || state.passengerDoorCycleArmed) && !passengerAutoHeatDoneThisTrip) {
                state.passengerDoorCycleArmed = true;
                if (doorClosedAtMs == 0L) {
                    doorClosedAtMs = SystemClock.elapsedRealtime();
                    mainHandler.removeCallbacks(passengerAutoHeatCheckRunnable);
                    mainHandler.postDelayed(passengerAutoHeatCheckRunnable, PASSENGER_DOOR_HOLD_MS + 100L);
                }
            }
            diagPassengerDoor = "закрыта (1)";
        } else {
            diagPassengerDoor = "val=" + doorPos;
        }
    }

    private void evaluateDriverAutoHeatLocked() {
        SharedPreferences prefs = appContext.getSharedPreferences("seat_prefs", Context.MODE_PRIVATE);
        boolean autoStart = prefs.getBoolean("auto_start", true);
        int threshold = prefs.getInt(PREF_CABIN_TEMP_THRESHOLD, DEFAULT_CABIN_THRESHOLD_C);
        int targetLevel = clamp(prefs.getInt("auto_start_level", 3), 1, 3);
        String thresholdStr = threshold > 0 ? "+" + threshold : String.valueOf(threshold);

        if (driverAutoHeatSessionDone) {
            state.driverAutoHeatEvaluated = true;
            state.driverAutoHeatTriggered = driverAutoHeatTriggeredThisSession;
            state.driverAutoHeatDiag = diagDriverAutoHeat;
            return;
        }

        if (!autoStart) {
            diagDriverAutoHeat = "ВЫКЛ в настройках (правило: салон ≤ " + thresholdStr + "°C)";
            state.driverAutoHeatEvaluated = false;
            state.driverAutoHeatTriggered = false;
            state.driverAutoHeatDiag = diagDriverAutoHeat;
            return;
        }

        if (state.connectionStatus != ClimateState.ConnectionStatus.CONNECTED) {
            diagDriverAutoHeat = "ожидание подключения CarHvacManager (порог ≤ " + thresholdStr + "°C)...";
            state.driverAutoHeatEvaluated = false;
            state.driverAutoHeatTriggered = false;
            state.driverAutoHeatDiag = diagDriverAutoHeat;
            return;
        }

        Float cabin = state.cabinTemp;
        if (cabin == null) {
            diagDriverAutoHeat = "ожидание температуры салона (порог ≤ " + thresholdStr + "°C)...";
            state.driverAutoHeatEvaluated = false;
            state.driverAutoHeatTriggered = false;
            state.driverAutoHeatDiag = diagDriverAutoHeat;
            return;
        }

        // Фиксируем однократное выполнение за текущую сессию процесса приложения
        driverAutoHeatSessionDone = true;
        state.driverAutoHeatEvaluated = true;

        if (cabin <= threshold) {
            driverAutoHeatTriggeredThisSession = true;
            state.driverAutoHeatTriggered = true;
            diagDriverAutoHeat = "ВКЛ при старте (салон " + ChanganVehicleProperties.formatSensorTemp(cabin)
                    + " ≤ " + thresholdStr + "°C, ур. " + targetLevel + ", 1 раз за сессию)";
            state.driverAutoHeatDiag = diagDriverAutoHeat;
            state.lastEventLog = "Автоподогрев водителя при старте: салон "
                    + ChanganVehicleProperties.formatSensorTemp(cabin) + " ≤ " + thresholdStr + "°C → ур. " + targetLevel;
            mainHandler.post(() -> {
                prefs.edit().putInt("driver_level", targetLevel).apply();
                setSeatHeat(ChanganVehicleProperties.AREA_DRIVER, targetLevel);
            });
        } else {
            driverAutoHeatTriggeredThisSession = false;
            state.driverAutoHeatTriggered = false;
            diagDriverAutoHeat = "НЕ включён: салон " + ChanganVehicleProperties.formatSensorTemp(cabin)
                    + " > " + thresholdStr + "°C (проверено 1 раз за сессию)";
            state.driverAutoHeatDiag = diagDriverAutoHeat;
            state.lastEventLog = "Автоподогрев водителя пропущен: салон "
                    + ChanganVehicleProperties.formatSensorTemp(cabin) + " > " + thresholdStr + "°C";
        }
    }

    private void evaluatePassengerDoorAutoHeatLocked() {
        SharedPreferences prefs = appContext.getSharedPreferences("seat_prefs", Context.MODE_PRIVATE);
        boolean autoStart = prefs.getBoolean("auto_start", true);
        Float cabin = state.cabinTemp;
        int threshold = prefs.getInt(PREF_CABIN_TEMP_THRESHOLD, DEFAULT_CABIN_THRESHOLD_C);
        String thresholdStr = threshold > 0 ? "+" + threshold : String.valueOf(threshold);
        int targetLevel = clamp(prefs.getInt("auto_start_level", 3), 1, 3);
        Integer doorPos = state.passengerDoorPos;
        boolean engineRunning = state.isEngineRunning();

        if (passengerAutoHeatDoneThisTrip) {
            doorClosedAtMs = 0L;
            state.passengerDoorDiag = "0x16400b00[4]=" + (doorPos != null ? doorPos : "--")
                    + " · автоподогрев пассажира уже сработал в поездке";
            return;
        }

        if (doorPos == null) {
            doorClosedAtMs = 0L;
            mainHandler.removeCallbacks(passengerAutoHeatCheckRunnable);
            state.passengerDoorDiag = "0x16400b00[4]: -- (" + diagPassengerDoor + ")";
            return;
        }

        if (doorPos == ChanganVehicleProperties.DOOR_STATUS_OPEN) {
            doorClosedAtMs = 0L;
            mainHandler.removeCallbacks(passengerAutoHeatCheckRunnable);
            state.passengerDoorDiag = "Дверь пассажира ОТКРЫТА (2) · цикл автоподогрева взведён (порог салона ≤ " + thresholdStr + "°C)";
            return;
        }

        if (!state.passengerDoorCycleArmed) {
            doorClosedAtMs = 0L;
            mainHandler.removeCallbacks(passengerAutoHeatCheckRunnable);
            state.passengerDoorDiag = "Дверь закрыта (1) · ждём открытия (салон ≤ " + thresholdStr + "°C)";
            return;
        }

        long nowElapsed = SystemClock.elapsedRealtime();
        if (doorClosedAtMs == 0L) {
            doorClosedAtMs = nowElapsed;
            mainHandler.removeCallbacks(passengerAutoHeatCheckRunnable);
            mainHandler.postDelayed(passengerAutoHeatCheckRunnable, PASSENGER_DOOR_HOLD_MS + 100L);
        }

        long elapsed = nowElapsed - doorClosedAtMs;
        if (elapsed < PASSENGER_DOOR_HOLD_MS) {
            String extra = !autoStart ? " · автозапуск ВЫКЛ"
                    : (!engineRunning ? " · СТОП: двигатель заглушен" : "");
            state.passengerDoorDiag = String.format(
                    Locale.US,
                    "Дверь закрыта после открытия · пауза %.1f/6.0с%s",
                    elapsed / 1000.0f,
                    extra
            );
            return;
        }

        if (!autoStart) {
            state.passengerDoorDiag = "СТОП: автозапуск в настройках ВЫКЛ (цикл двери готов)";
            return;
        }
        if (!engineRunning) {
            String engTxt = state.engineStatus != null ? String.valueOf(state.engineStatus) : "--";
            state.passengerDoorDiag = "СТОП: двигатель заглушен (0x21400fa3=" + engTxt + ")";
            return;
        }
        if (cabin == null) {
            state.passengerDoorDiag = "СТОП: нет данных температуры салона";
            return;
        }
        if (cabin > threshold) {
            state.passengerDoorDiag = "СТОП: салон " + ChanganVehicleProperties.formatSensorTemp(cabin)
                    + " > порога " + thresholdStr + "°C";
            return;
        }

        passengerAutoHeatDoneThisTrip = true;
        state.passengerAutoHeatTriggered = true;
        state.passengerDoorDiag = "Дверь 2→1 (+6с) · салон " + ChanganVehicleProperties.formatSensorTemp(cabin)
                + " ≤ " + thresholdStr + "°C · ВКЛ (ур. " + targetLevel + ")";
        state.lastEventLog = "Автоподогрев пассажира (0x16400b00[4] 2→1 +6с, салон "
                + ChanganVehicleProperties.formatSensorTemp(cabin) + " ≤ " + thresholdStr + "°C): уровень " + targetLevel;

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

    private void verifyPassengerDoorAutoHeat() {
        synchronized (lock) {
            evaluatePassengerDoorAutoHeatLocked();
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
        boolean autoStart = prefs.getBoolean("auto_start", true);
        int threshold = prefs.getInt(PREF_CABIN_TEMP_THRESHOLD, DEFAULT_CABIN_THRESHOLD_C);
        String thresholdStr = threshold > 0 ? "+" + threshold : String.valueOf(threshold);
        int autoLvl = clamp(prefs.getInt("auto_start_level", 3), 1, 3);
        synchronized (lock) {
            StringBuilder sb = new StringBuilder();
            sb.append("CarService: ").append(state.connectionStatus)
                    .append(" (CarProperty=").append(propertyManagerObj != null ? "OK" : "НЕТ")
                    .append(", CarSensor=").append(sensorManagerObj != null ? "OK" : "НЕТ").append(")\n");
            sb.append("Водитель (при старте): ").append(diagDriverAutoHeat).append("\n");
            sb.append("Двигатель / генератор (0x21400fa3, зона 0): ")
                    .append(state.engineStatus != null ? state.engineStatus : "--")
                    .append(" · ").append(ChanganVehicleProperties.formatEngineStatusLabel(state.engineStatus))
                    .append(" [").append(diagEngineStatus).append("]\n");
            sb.append("Дверь пассажира (0x16400b00, зона 4): ")
                    .append(state.passengerDoorPos != null ? state.passengerDoorPos : "--")
                    .append(" (1=закр., 2=откр.) · цикл=")
                    .append(state.passengerDoorCycleArmed ? "ВЗВЕДЁН" : "ждёт открытия")
                    .append(" [").append(diagPassengerDoor).append("]\n");
            sb.append("Условия: автозапуск=").append(autoStart ? "ВКЛ" : "ВЫКЛ")
                    .append(", салон=").append(ChanganVehicleProperties.formatSensorTemp(state.cabinTemp))
                    .append(", улица=").append(ChanganVehicleProperties.formatSensorTemp(state.getEffectiveOutsideTemp()))
                    .append(", порог салона ≤ ").append(thresholdStr).append("°C")
                    .append(", уровень=").append(autoLvl);
            if (passengerAutoHeatDoneThisTrip) {
                sb.append(" (пассажир сработал в поездке)");
            }
            sb.append("\n0x21403456 (нити лоб.): тип=")
                    .append(windshieldHeatValueType == Boolean.class ? "Boolean" : "Int")
                    .append(", осн. зона=").append(ChanganVehicleProperties.hex(windshieldHeatArea));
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

    public void cycleFanDirection() {
        int cur;
        synchronized (lock) {
            cur = state.fanDirection;
        }
        int next;
        switch (cur) {
            case ChanganVehicleProperties.FAN_DIR_FACE:
                next = ChanganVehicleProperties.FAN_DIR_FACE_FLOOR;
                break;
            case ChanganVehicleProperties.FAN_DIR_FACE_FLOOR:
                next = ChanganVehicleProperties.FAN_DIR_FLOOR;
                break;
            case ChanganVehicleProperties.FAN_DIR_FLOOR:
                next = ChanganVehicleProperties.FAN_DIR_DEFROST_FLOOR;
                break;
            default:
                next = ChanganVehicleProperties.FAN_DIR_FACE;
                break;
        }
        setFanDirection(next);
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

    private int[] getWindshieldCandidateAreas() {
        LinkedHashSet<Integer> set = new LinkedHashSet<>();
        set.add(windshieldHeatArea);
        int[] cfgAreas = windshieldHeatConfigAreas;
        if (cfgAreas != null) {
            for (int a : cfgAreas) set.add(a);
        }
        set.add(ChanganVehicleProperties.AREA_VEHICLE_GLOBAL);
        set.add(ChanganVehicleProperties.AREA_GLOBAL);
        set.add(ChanganVehicleProperties.AREA_CABIN);
        int[] res = new int[set.size()];
        int i = 0;
        for (Integer v : set) res[i++] = v;
        return res;
    }

    public void setFrontDefrost(boolean on) {
        final int gen;
        final boolean needFanBoost;
        final boolean needPowerOn;
        final int prevDir;
        synchronized (lock) {
            gen = ++frontDefrostWriteGen;
            needPowerOn = on && !state.powerOn;
            needFanBoost = on && (!state.powerOn || state.fanSpeedAck <= 0);
            prevDir = state.fanDirection;
            if (on && prevDir != ChanganVehicleProperties.FAN_DIR_DEFROST
                    && prevDir != ChanganVehicleProperties.FAN_DIR_DEFROST_FLOOR) {
                frontDefrostPrevFanDir = prevDir;
            }
        }

        // Воздушный обдув лобового: 0x13400504, areaId = 1, Int: 2 = ВКЛ / 1 = ВЫКЛ
        int targetVal = on ? 2 : 1;
        sendInt(ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_FRONT, targetVal,
                () -> state.frontDefrostOn = on);

        if (needPowerOn) {
            sendInt(ChanganVehicleProperties.HVAC_POWER_ON, ChanganVehicleProperties.AREA_FRONT_ROW, 3,
                    () -> state.powerOn = true);
        }
        if (needFanBoost) {
            // Запускаем ненулевую скорость вентилятора, чтобы заслонки и реальный обдув гарантированно стартовали
            mainHandler.postDelayed(() -> {
                synchronized (lock) {
                    if (gen != frontDefrostWriteGen || !state.frontDefrostOn) return;
                }
                if (getCurrentState().fanSpeedAck <= 0) {
                    setFanSpeed(3);
                }
            }, needPowerOn ? 180L : 80L);
        }

        if (!on && frontDefrostPrevFanDir != null) {
            final int restoreDir = frontDefrostPrevFanDir;
            frontDefrostPrevFanDir = null;
            if (prevDir == ChanganVehicleProperties.FAN_DIR_DEFROST) {
                setFanDirection(restoreDir);
            }
        }

        scheduleVerifyFrontDefrost(gen, on, targetVal);
    }

    public void setFrontWindshieldHeat(boolean on) {
        final int gen;
        final int[] candidates = getWindshieldCandidateAreas();
        final int primaryArea = candidates[0];
        final boolean useBooleanFirst = (windshieldHeatValueType == Boolean.class);
        synchronized (lock) {
            gen = ++windshieldWriteGen;
        }
        // Подогрев лобового (нити): 0x21403456, тип определяется CarPropertyConfig (Boolean или Int 1=ВКЛ/2=ВЫКЛ)
        if (useBooleanFirst) {
            sendBoolean(
                    ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM,
                    primaryArea,
                    on,
                    () -> state.windshieldHeatOn = on
            );
        } else {
            int targetVal = on ? 1 : 2;
            sendInt(
                    ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM,
                    primaryArea,
                    targetVal,
                    () -> state.windshieldHeatOn = on
            );
        }
        scheduleVerifyAndRetryWindshield(gen, on, candidates, useBooleanFirst);
    }

    public void setRearDefrost(boolean on) {
        // Заднее и зеркала (нити): 0x13400504, areaId = 2 — ИНВЕРТИРОВАНО: Int 1 = ВКЛ / 2 = ВЫКЛ
        int targetVal = on ? 1 : 2;
        sendInt(ChanganVehicleProperties.HVAC_DEFROSTER, ChanganVehicleProperties.AREA_WINDSHIELD_REAR, targetVal,
                () -> state.rearDefrostOn = on);
        scheduleVerifyDefroster(ChanganVehicleProperties.AREA_WINDSHIELD_REAR, targetVal, "Заднее и зеркала");
    }

    private void scheduleVerifyFrontDefrost(int gen, boolean targetOn, int targetVal) {
        mainHandler.postDelayed(() -> ioExecutor.execute(() -> {
            synchronized (lock) {
                if (gen != frontDefrostWriteGen) return;
            }
            PropReadResult r = readIntDetailedSync(ChanganVehicleProperties.HVAC_DEFROSTER,
                    ChanganVehicleProperties.AREA_WINDSHIELD_FRONT);
            if (r.hasAvailableInt() && r.intVal == targetVal) {
                synchronized (lock) {
                    if (gen != frontDefrostWriteGen) return;
                    state.frontDefrostOn = targetOn;
                    state.lastEventLog = "Обдув лоб.: " + (targetOn ? "ВКЛ" : "ВЫКЛ")
                            + " (0x13400504[1]=" + r.intVal + ", вент.=" + state.fanSpeedAck + ")";
                }
                notifyAllListeners();
                return;
            }

            if (targetOn) {
                // Резервный путь через направление обдува HVAC_FAN_DIRECTION = 4 (DEFROST)
                tryWriteIntDirect(true, ChanganVehicleProperties.HVAC_FAN_DIRECTION,
                        ChanganVehicleProperties.AREA_FRONT_ROW, ChanganVehicleProperties.FAN_DIR_DEFROST);
                tryWriteIntDirect(false, ChanganVehicleProperties.HVAC_FAN_DIRECTION,
                        ChanganVehicleProperties.AREA_FRONT_ROW, ChanganVehicleProperties.FAN_DIR_DEFROST);
                tryWriteIntDirect(false, ChanganVehicleProperties.HVAC_DEFROSTER,
                        ChanganVehicleProperties.AREA_WINDSHIELD_FRONT, targetVal);

                mainHandler.postDelayed(() -> ioExecutor.execute(() -> {
                    synchronized (lock) {
                        if (gen != frontDefrostWriteGen) return;
                    }
                    PropReadResult dRead = readIntDetailedSync(ChanganVehicleProperties.HVAC_FAN_DIRECTION,
                            ChanganVehicleProperties.AREA_FRONT_ROW);
                    PropReadResult fRead = readIntDetailedSync(ChanganVehicleProperties.HVAC_DEFROSTER,
                            ChanganVehicleProperties.AREA_WINDSHIELD_FRONT);
                    if (!dRead.hasAvailableInt() || dRead.intVal != ChanganVehicleProperties.FAN_DIR_DEFROST) {
                        // Если DEFROST(4) не принят, пробуем DEFROST_FLOOR(5)
                        tryWriteIntDirect(true, ChanganVehicleProperties.HVAC_FAN_DIRECTION,
                                ChanganVehicleProperties.AREA_FRONT_ROW, ChanganVehicleProperties.FAN_DIR_DEFROST_FLOOR);
                    }
                    synchronized (lock) {
                        if (gen != frontDefrostWriteGen) return;
                        if (fRead.hasAvailableInt() && fRead.intVal == 2) {
                            state.frontDefrostOn = true;
                            state.lastEventLog = "Обдув лоб.: ВКЛ (0x13400504[1]=2, вент.=" + state.fanSpeedAck + ")";
                        } else if (dRead.hasAvailableInt() && (dRead.intVal == ChanganVehicleProperties.FAN_DIR_DEFROST
                                || dRead.intVal == ChanganVehicleProperties.FAN_DIR_DEFROST_FLOOR)) {
                            state.fanDirection = dRead.intVal;
                            state.frontDefrostOn = true;
                            state.lastEventLog = "Обдув лоб. (0x15400501=" + dRead.intVal + ", вент.=" + state.fanSpeedAck + ")";
                        } else {
                            state.lastEventLog = "Обдув лоб.: ответ 0x13400504[1]=" + fRead.describe()
                                    + ", dir=" + dRead.describe();
                        }
                    }
                    notifyAllListeners();
                }), 300L);
            } else {
                synchronized (lock) {
                    if (gen != frontDefrostWriteGen) return;
                    if (r.hasAvailableInt()) {
                        state.frontDefrostOn = (r.intVal == 2);
                        state.lastEventLog = "Обдув лоб.: " + (state.frontDefrostOn ? "ВКЛ" : "ВЫКЛ")
                                + " (0x13400504[1]=" + r.intVal + ")";
                    } else {
                        state.lastEventLog = "Обдув лоб. ВЫКЛ ответ: " + r.describe();
                    }
                }
                notifyAllListeners();
            }
        }), 280L);
    }

    private void scheduleVerifyDefroster(int areaId, int targetVal, String label) {
        mainHandler.postDelayed(() -> ioExecutor.execute(() -> {
            PropReadResult r = readIntDetailedSync(ChanganVehicleProperties.HVAC_DEFROSTER, areaId);
            synchronized (lock) {
                if (r.hasAvailableInt()) {
                    // Заднее и зеркала (area 2) инвертированы: 1 = ВКЛ / 2 = ВЫКЛ
                    boolean actualOn = (areaId == ChanganVehicleProperties.AREA_WINDSHIELD_REAR)
                            ? (r.intVal == 1)
                            : (r.intVal == 2);
                    if (areaId == ChanganVehicleProperties.AREA_WINDSHIELD_FRONT) {
                        state.frontDefrostOn = actualOn;
                    } else if (areaId == ChanganVehicleProperties.AREA_WINDSHIELD_REAR) {
                        state.rearDefrostOn = actualOn;
                    }
                    state.lastEventLog = label + ": " + (actualOn ? "ВКЛ" : "ВЫКЛ")
                            + " (0x13400504[" + areaId + "]=" + r.intVal + ")";
                } else {
                    state.lastEventLog = label + " (0x13400504[" + areaId + "]=" + targetVal + ") ответ: " + r.describe();
                }
            }
            notifyAllListeners();
        }), 280L);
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

    private boolean matchesWindshieldTarget(PropReadResult r, boolean targetOn, int targetIntVal) {
        if (!r.found || r.status != STATUS_AVAILABLE) return false;
        if (r.boolVal != null) return r.boolVal == targetOn;
        return r.intVal != null && r.intVal == targetIntVal;
    }

    private void scheduleVerifyAndRetryWindshield(int gen, boolean targetOn, int[] candidates, boolean usedBoolean) {
        final int targetIntVal = targetOn ? 1 : 2;
        mainHandler.postDelayed(() -> ioExecutor.execute(() -> {
            synchronized (lock) {
                if (gen != windshieldWriteGen) return;
            }
            for (int area : candidates) {
                PropReadResult r = readAnyDetailedSync(ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, area);
                if (matchesWindshieldTarget(r, targetOn, targetIntVal)) {
                    synchronized (lock) {
                        if (gen != windshieldWriteGen) return;
                        windshieldHeatArea = area;
                        if (r.boolVal != null) windshieldHeatValueType = Boolean.class;
                        state.windshieldHeatOn = targetOn;
                        state.lastEventLog = "Подогрев лоб.: " + (targetOn ? "ВКЛ" : "ВЫКЛ")
                                + " (0x21403456 " + (r.boolVal != null ? "Bool=" + r.boolVal : "Int=" + r.intVal)
                                + ", Area " + ChanganVehicleProperties.hex(area) + ")";
                    }
                    notifyAllListeners();
                    return;
                }
            }

            // Повторная запись по всем зонам-кандидатам (0x1000000, 0x0, 0x1) через оба канала
            for (int area : candidates) {
                if (usedBoolean) {
                    tryWriteBooleanDirect(true, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, area, targetOn);
                    tryWriteBooleanDirect(false, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, area, targetOn);
                } else {
                    tryWriteIntDirect(false, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, area, targetIntVal);
                    tryWriteIntDirect(true, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, area, targetIntVal);
                }
            }
            // Безопасная резервная попытка альтернативным типом (Boolean <-> Int)
            for (int area : candidates) {
                if (usedBoolean) {
                    tryWriteIntDirect(false, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, area, targetIntVal);
                    tryWriteIntDirect(true, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, area, targetIntVal);
                } else {
                    tryWriteBooleanDirect(false, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, area, targetOn);
                    tryWriteBooleanDirect(true, ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, area, targetOn);
                }
            }

            mainHandler.postDelayed(() -> ioExecutor.execute(() -> {
                synchronized (lock) {
                    if (gen != windshieldWriteGen) return;
                }
                PropReadResult best = null;
                int confirmedArea = candidates[0];
                boolean confirmed = false;
                for (int area : candidates) {
                    PropReadResult f = readAnyDetailedSync(ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM, area);
                    if (matchesWindshieldTarget(f, targetOn, targetIntVal)) {
                        confirmed = true;
                        confirmedArea = area;
                        best = f;
                        break;
                    }
                    if (best == null || (f.status == STATUS_AVAILABLE && best.status != STATUS_AVAILABLE) || (f.found && !best.found)) {
                        best = f;
                    }
                }
                if (best == null) {
                    best = new PropReadResult(false, -1, null, null, "нет ответа");
                }

                synchronized (lock) {
                    if (gen != windshieldWriteGen) return;
                    if (confirmed) {
                        windshieldHeatArea = confirmedArea;
                        if (best.boolVal != null) windshieldHeatValueType = Boolean.class;
                        state.windshieldHeatOn = targetOn;
                        state.lastEventLog = "Подогрев лоб.: " + (targetOn ? "ВКЛ" : "ВЫКЛ")
                                + " (0x21403456 " + (best.boolVal != null ? "Bool=" + best.boolVal : "Int=" + best.intVal)
                                + ", Area " + ChanganVehicleProperties.hex(confirmedArea) + ")";
                    } else {
                        if (best.boolVal != null) {
                            state.windshieldHeatOn = best.boolVal;
                        } else if (best.hasAvailableInt()) {
                            state.windshieldHeatOn = (best.intVal == 1);
                        }
                        state.lastEventLog = "Подогрев лоб. (0x21403456, тип="
                                + (windshieldHeatValueType == Boolean.class ? "Bool" : "Int")
                                + ") не принят ECU: " + best.describe();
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
        if (areaId != ChanganVehicleProperties.AREA_DRIVER && areaId != ChanganVehicleProperties.AREA_PASSENGER) {
            return;
        }
        int clamped = clamp(level, 0, 3);
        sendInt(ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, areaId, clamped, () -> {
            if (areaId == ChanganVehicleProperties.AREA_DRIVER) {
                state.driverSeatHeat = clamped;
            } else if (areaId == ChanganVehicleProperties.AREA_PASSENGER) {
                state.passengerSeatHeat = clamped;
            }
        });
        scheduleVerifySeatHeat(areaId, 260L);
    }

    public void turnOffAllSeats() {
        setSeatHeat(ChanganVehicleProperties.AREA_DRIVER, 0);
        setSeatHeat(ChanganVehicleProperties.AREA_PASSENGER, 0);
    }

    private void scheduleVerifySeatHeat(int areaId, long delayMs) {
        mainHandler.postDelayed(() -> ioExecutor.execute(() -> {
            readSingleIntFromHal(ChanganVehicleProperties.HVAC_SEAT_TEMPERATURE, areaId);
            notifyAllListeners();
        }), delayMs);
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
        synchronized (lock) {
            state.steeringWheelHeat = clamped;
            state.lastEventLog = "Подогрев руля (0x1140050d / 0x29403558) = " + clamped;
        }
        notifyAllListeners();
        ioExecutor.execute(() -> {
            boolean sent = trySendIntStrict(ChanganVehicleProperties.HVAC_STEERING_WHEEL_HEAT,
                    ChanganVehicleProperties.AREA_GLOBAL, clamped);
            if (!sent) {
                sent = trySendIntStrict(ChanganVehicleProperties.STEERING_WHEEL_HEAT_SET,
                        ChanganVehicleProperties.AREA_GLOBAL, clamped);
            }
            if (!sent) {
                recordWriteError(ChanganVehicleProperties.HVAC_STEERING_WHEEL_HEAT,
                        ChanganVehicleProperties.AREA_GLOBAL,
                        new IllegalStateException("ECU не принял команду подогрева руля"));
            }
        });
    }

    private boolean trySendIntStrict(int propId, int areaId, int value) {
        Object hvacMgr;
        Method hvacSet;
        Object propMgr;
        Method propSet;
        synchronized (lock) {
            hvacMgr = hvacManagerObj;
            hvacSet = mHvacSetInt;
            propMgr = propertyManagerObj;
            propSet = mPropSetIntProperty;
        }
        if (hvacMgr != null && hvacSet != null) {
            try {
                invokeUnwrapped(hvacSet, hvacMgr, propId, areaId, value);
                return true;
            } catch (Throwable ignored) {
            }
        }
        if (propMgr != null && propSet != null) {
            try {
                invokeUnwrapped(propSet, propMgr, propId, areaId, value);
                return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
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

    private void tryWriteBooleanDirect(boolean useHvac, int propId, int areaId, boolean value) {
        Object mgr;
        Method setter;
        synchronized (lock) {
            if (useHvac) {
                mgr = hvacManagerObj;
                setter = mHvacSetBoolean;
            } else {
                mgr = propertyManagerObj;
                setter = mPropSetBooleanProperty;
            }
        }
        if (mgr == null || setter == null) return;
        try {
            invokeUnwrapped(setter, mgr, propId, areaId, value);
        } catch (Throwable ignored) {
        }
    }

    private PropReadResult readIntDetailedSync(int propId, int areaId) {
        return readAnyDetailedSync(propId, areaId);
    }

    private PropReadResult readAnyDetailedSync(int propId, int areaId) {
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
                    Boolean boolVal = (raw instanceof Boolean) ? (Boolean) raw : null;
                    return new PropReadResult(true, status, intVal, boolVal, null);
                }
            } catch (Throwable t) {
                Throwable cause = unwrapCause(t);
                if (hvacMgr == null || (mHvacGetInt == null && mHvacGetBoolean == null)) {
                    return new PropReadResult(false, -1, null, null, safeMsg(cause));
                }
            }
        }
        if (hvacMgr != null && windshieldHeatValueType == Boolean.class
                && propId == ChanganVehicleProperties.HVAC_FRONT_WINDSHIELD_WARM && mHvacGetBoolean != null) {
            try {
                Object raw = invokeUnwrapped(mHvacGetBoolean, hvacMgr, propId, areaId);
                if (raw instanceof Boolean) {
                    return new PropReadResult(true, STATUS_AVAILABLE, null, (Boolean) raw, null);
                }
            } catch (Throwable ignored) {
            }
        }
        if (hvacMgr != null && mHvacGetInt != null) {
            try {
                Object raw = invokeUnwrapped(mHvacGetInt, hvacMgr, propId, areaId);
                if (raw instanceof Number) {
                    return new PropReadResult(true, STATUS_AVAILABLE, ((Number) raw).intValue(), null, null);
                }
            } catch (Throwable t) {
                if (mHvacGetBoolean != null) {
                    try {
                        Object rawBool = invokeUnwrapped(mHvacGetBoolean, hvacMgr, propId, areaId);
                        if (rawBool instanceof Boolean) {
                            return new PropReadResult(true, STATUS_AVAILABLE, null, (Boolean) rawBool, null);
                        }
                    } catch (Throwable ignored) {
                    }
                }
                return new PropReadResult(false, -1, null, null, safeMsg(unwrapCause(t)));
            }
        }
        return new PropReadResult(false, -1, null, null, "null");
    }

    private static final class PropReadResult {
        final boolean found;
        final int status;
        final Integer intVal;
        final Boolean boolVal;
        final String error;

        PropReadResult(boolean found, int status, Integer intVal, Boolean boolVal, String error) {
            this.found = found;
            this.status = status;
            this.intVal = intVal;
            this.boolVal = boolVal;
            this.error = error;
        }

        boolean hasAvailableInt() {
            return found && status == STATUS_AVAILABLE && intVal != null;
        }

        String describe() {
            if (error != null && !error.isEmpty()) return error;
            if (!found) return "нет ответа";
            if (boolVal != null) return "bool=" + boolVal + ", sts=" + status;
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
