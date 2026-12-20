package com.changan.seatheater;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import java.util.LinkedHashMap;
import java.util.Map;

public class MainActivity extends AppCompatActivity {
    private TextView tvStatus, tvSensorsTemp, tvAirQuality, tvLastEvent, tvFallbackReason, tvAppVersion;
    private TextView tvEngineStatus, tvEngineStatusRaw, tvDriverAutoHeat, tvPassengerOccupancy;
    private TextView tvRearDefrostStatus, tvRearDefrostCountdown, tvRearAutoDiag;
    private TextView tvTempSet, tvFanSpeed, tvWheelHeat;
    private TextView tvDriverLevel, tvPassengerLevel, tvDriverVentLevel, tvPassengerVentLevel;
    private TextView tvTempThreshold, tvAutoLevel, tvTimer, tvFloatingStatus;

    private LinearLayout bannerFallback, rowFloatingToggle, layoutTabClimate, layoutTabRearDefrost;
    private RearDefrostGraphicView viewRearDefrostGraphic;
    private Button btnEnableAccessibility, btnClimateMap, btnBackgroundSettings;
    private Button btnTabClimate, btnTabRearDefrost, btnOpenRearTab;
    private Button btnRearManualToggle, btnRearAutoToggle, btnRearTimer5, btnRearTimer10, btnRearTimer15;
    private ImageView ivDriverHeatWaves, ivPassengerHeatWaves;
    private View vDriverBar1, vDriverBar2, vDriverBar3;
    private View vPassengerBar1, vPassengerBar2, vPassengerBar3;

    private SeekBar sbFanSpeed, sbDriver, sbPassenger, sbDriverVent, sbPassengerVent;
    private SeekBar sbTempThreshold, sbAutoLevel, sbTimer;
    private Switch swAutoStart, swFloating;

    private Button btnPower, btnAuto, btnAc, btnRecirc;
    private Button btnDirDefrost, btnDirFace, btnDirFaceFloor, btnDirFloor, btnDirDefrostFloor;
    private Button btnCheckUpdate, btnChangelog, btnPassengerDiag;

    private ChanganClimateController climateController;
    private ClimateState currentState = new ClimateState();
    private SharedPreferences prefs;
    private Map<String, ChanganClimateController.HalPropertySnapshot> baselineHalSnapshot = null;

    private final Handler timerHandler = new Handler(Looper.getMainLooper());
    private Runnable turnOffRunnable;
    private final Runnable liveSyncRunnable = new Runnable() {
        @Override
        public void run() {
            if (!startupFailed && climateController != null && !isCarServiceBlocked()) {
                climateController.refreshLiveClimateState();
            }
            timerHandler.postDelayed(this, 1200L);
        }
    };
    private final Runnable rearCountdownRunnable = new Runnable() {
        @Override
        public void run() {
            if (!startupFailed) {
                updateRearDefrostCountdownUi();
            }
            timerHandler.postDelayed(this, 1000L);
        }
    };
    private final int[] timerOptions = {0, 5, 10, 15, 20, 30, 45};
    private boolean isSyncingUi = false;
    private boolean isSyncingFloatingSwitch = false;
    private boolean handledDriverAutoOff = false;
    private boolean handledPassengerAutoOff = false;
    private boolean startupFailed = false;
    private boolean showingRearTab = false;

    private final ChanganClimateController.Listener climateListener = this::renderClimateState;

    public static int computeTaps(int current, int target, boolean reverseCycle) {
        if (current == target) return 0;
        if (!reverseCycle) {
            return (target - current + 4) % 4;
        }
        int[] order = {0, 3, 2, 1};
        int curIdx = 0;
        int tgtIdx = 0;
        for (int i = 0; i < order.length; i++) {
            if (order[i] == current) curIdx = i;
            if (order[i] == target) tgtIdx = i;
        }
        return (tgtIdx - curIdx + 4) % 4;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("seat_prefs", MODE_PRIVATE);
        try {
            setContentView(R.layout.activity_main);
            climateController = ChanganClimateController.getInstance(this);

            bindViews();
            initSavedSettings();
            bindClimateActions();
            bindRearDefrostTabActions();
            bindSeatActions();
            selectTab(false);
            ensureFloatingServiceOnStartup();
            updateFloatingSwitchUi();

            String lastCrash = prefs.getString(SeatHeaterApp.KEY_LAST_CRASH, null);
            if (lastCrash != null && !lastCrash.isEmpty()) {
                tvLastEvent.setText("Предыдущий сбой: " + lastCrash.replace('\n', ' '));
            }
            AppChangelog.showIfUpdated(this);
            OtaUpdater.checkForUpdate(this, false);
        } catch (Throwable t) {
            startupFailed = true;
            SeatHeaterApp.saveCrashTrace(getApplication(), "MainActivity.onCreate", t);
            showFallbackCrashScreen(t);
        }
    }

    private void showFallbackCrashScreen(Throwable t) {
        java.io.StringWriter sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.parseColor("#0B0C10"));
        sv.setPadding(32, 96, 32, 32);
        TextView tv = new TextView(this);
        tv.setTextColor(Color.parseColor("#FFAB91"));
        tv.setTextSize(14f);
        tv.setText("Ошибка запуска интерфейса:\n\n" + sw.toString());
        sv.addView(tv);
        setContentView(sv);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!startupFailed && climateController != null) {
            try {
                climateController.retain(climateListener);
            } catch (Throwable t) {
                SeatHeaterApp.saveCrashTrace(getApplication(), "MainActivity.onStart", t);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!startupFailed) {
            ensureFloatingServiceOnStartup();
            updateFloatingSwitchUi();
            if (currentState != null) {
                renderClimateState(currentState);
            }
            if (climateController != null) {
                climateController.refreshLiveClimateState();
            }
            timerHandler.postDelayed(this::updateFloatingSwitchUi, 350L);
            timerHandler.removeCallbacks(liveSyncRunnable);
            timerHandler.postDelayed(liveSyncRunnable, 1200L);
            timerHandler.removeCallbacks(rearCountdownRunnable);
            timerHandler.post(rearCountdownRunnable);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        timerHandler.removeCallbacks(liveSyncRunnable);
        timerHandler.removeCallbacks(rearCountdownRunnable);
    }

    @Override
    protected void onStop() {
        super.onStop();
        timerHandler.removeCallbacks(liveSyncRunnable);
        timerHandler.removeCallbacks(rearCountdownRunnable);
        if (climateController != null) {
            try {
                climateController.release(climateListener);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        timerHandler.removeCallbacks(liveSyncRunnable);
        timerHandler.removeCallbacks(rearCountdownRunnable);
        if (turnOffRunnable != null) {
            timerHandler.removeCallbacks(turnOffRunnable);
        }
    }

    private void bindViews() {
        tvStatus = findViewById(R.id.tvStatus);
        tvSensorsTemp = findViewById(R.id.tvSensorsTemp);
        tvEngineStatus = findViewById(R.id.tvEngineStatus);
        tvEngineStatusRaw = findViewById(R.id.tvEngineStatusRaw);
        tvAirQuality = findViewById(R.id.tvAirQuality);
        tvLastEvent = findViewById(R.id.tvLastEvent);
        tvFallbackReason = findViewById(R.id.tvFallbackReason);
        bannerFallback = findViewById(R.id.bannerFallback);
        btnEnableAccessibility = findViewById(R.id.btnEnableAccessibility);
        btnClimateMap = findViewById(R.id.btnClimateMap);

        tvTempSet = findViewById(R.id.tvTempSet);
        tvFanSpeed = findViewById(R.id.tvFanSpeed);
        tvWheelHeat = findViewById(R.id.tvWheelHeat);

        tvDriverLevel = findViewById(R.id.tvDriverLevel);
        tvPassengerLevel = findViewById(R.id.tvPassengerLevel);
        tvDriverVentLevel = findViewById(R.id.tvDriverVentLevel);
        tvPassengerVentLevel = findViewById(R.id.tvPassengerVentLevel);
        tvDriverAutoHeat = findViewById(R.id.tvDriverAutoHeat);
        tvPassengerOccupancy = findViewById(R.id.tvPassengerOccupancy);
        tvTempThreshold = findViewById(R.id.tvTempThreshold);
        tvAutoLevel = findViewById(R.id.tvAutoLevel);
        tvTimer = findViewById(R.id.tvTimer);
        tvFloatingStatus = findViewById(R.id.tvFloatingStatus);

        ivDriverHeatWaves = findViewById(R.id.ivDriverHeatWaves);
        ivPassengerHeatWaves = findViewById(R.id.ivPassengerHeatWaves);
        vDriverBar1 = findViewById(R.id.vDriverBar1);
        vDriverBar2 = findViewById(R.id.vDriverBar2);
        vDriverBar3 = findViewById(R.id.vDriverBar3);
        vPassengerBar1 = findViewById(R.id.vPassengerBar1);
        vPassengerBar2 = findViewById(R.id.vPassengerBar2);
        vPassengerBar3 = findViewById(R.id.vPassengerBar3);

        sbFanSpeed = findViewById(R.id.sbFanSpeed);
        sbDriver = findViewById(R.id.sbDriver);
        sbPassenger = findViewById(R.id.sbPassenger);
        sbDriverVent = findViewById(R.id.sbDriverVent);
        sbPassengerVent = findViewById(R.id.sbPassengerVent);
        sbTempThreshold = findViewById(R.id.sbTempThreshold);
        sbAutoLevel = findViewById(R.id.sbAutoLevel);
        sbTimer = findViewById(R.id.sbTimer);
        swAutoStart = findViewById(R.id.swAutoStart);
        rowFloatingToggle = findViewById(R.id.rowFloatingToggle);
        swFloating = findViewById(R.id.swFloating);
        btnBackgroundSettings = findViewById(R.id.btnBackgroundSettings);

        btnPower = findViewById(R.id.btnPower);
        btnAuto = findViewById(R.id.btnAuto);
        btnAc = findViewById(R.id.btnAc);
        btnRecirc = findViewById(R.id.btnRecirc);

        tvAppVersion = findViewById(R.id.tvAppVersion);
        if (tvAppVersion != null) {
            tvAppVersion.setText("v" + BuildConfig.VERSION_NAME);
        }

        btnTabClimate = findViewById(R.id.btnTabClimate);
        btnTabRearDefrost = findViewById(R.id.btnTabRearDefrost);
        btnOpenRearTab = findViewById(R.id.btnOpenRearTab);
        layoutTabClimate = findViewById(R.id.layoutTabClimate);
        layoutTabRearDefrost = findViewById(R.id.layoutTabRearDefrost);

        viewRearDefrostGraphic = findViewById(R.id.viewRearDefrostGraphic);
        tvRearDefrostStatus = findViewById(R.id.tvRearDefrostStatus);
        tvRearDefrostCountdown = findViewById(R.id.tvRearDefrostCountdown);
        tvRearAutoDiag = findViewById(R.id.tvRearAutoDiag);
        btnRearManualToggle = findViewById(R.id.btnRearManualToggle);
        btnRearAutoToggle = findViewById(R.id.btnRearAutoToggle);
        btnRearTimer5 = findViewById(R.id.btnRearTimer5);
        btnRearTimer10 = findViewById(R.id.btnRearTimer10);
        btnRearTimer15 = findViewById(R.id.btnRearTimer15);

        btnDirDefrost = findViewById(R.id.btnDirDefrost);
        btnDirFace = findViewById(R.id.btnDirFace);
        btnDirFaceFloor = findViewById(R.id.btnDirFaceFloor);
        btnDirFloor = findViewById(R.id.btnDirFloor);
        btnDirDefrostFloor = findViewById(R.id.btnDirDefrostFloor);

        btnCheckUpdate = findViewById(R.id.btnCheckUpdate);
        btnChangelog = findViewById(R.id.btnChangelog);
        btnPassengerDiag = findViewById(R.id.btnPassengerDiag);

        attachSeekBarTouchHelper(sbFanSpeed);
        attachSeekBarTouchHelper(sbDriver);
        attachSeekBarTouchHelper(sbPassenger);
        attachSeekBarTouchHelper(sbDriverVent);
        attachSeekBarTouchHelper(sbPassengerVent);
        attachSeekBarTouchHelper(sbTempThreshold);
        attachSeekBarTouchHelper(sbAutoLevel);
        attachSeekBarTouchHelper(sbTimer);
    }

    private void attachSeekBarTouchHelper(SeekBar sb) {
        if (sb == null) return;
        sb.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                if (v.getParent() != null) {
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (v.getParent() != null) {
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                }
            }
            return false;
        });
    }

    private void bindClimateActions() {
        Button btnOpenStockClimate = findViewById(R.id.btnOpenStockClimate);
        btnOpenStockClimate.setOnClickListener(v -> {
            if (!ChanganClimateController.openStockClimateDeepLink(this)) {
                Toast.makeText(this, "Не найдено окно штатного климата", Toast.LENGTH_SHORT).show();
            }
        });

        btnEnableAccessibility.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                Toast.makeText(this, "Включите «UNI-S Климат (Дублёр)»", Toast.LENGTH_LONG).show();
            } catch (Throwable e) {
                Toast.makeText(this, "Откройте Настройки -> Спецвозможности", Toast.LENGTH_LONG).show();
            }
        });

        btnClimateMap.setOnClickListener(v -> showClimateMapDialog());

        findViewById(R.id.btnTempMinus).setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("Температура −", null,
                        new String[]{"temp_down", "temp_minus", "minus", "−", "-"}, true);
                return;
            }
            float cur = currentState.targetTempSet != null ? currentState.targetTempSet : 22.0f;
            climateController.setClimateTemp(cur - ChanganVehicleProperties.TEMP_STEP_C);
        });

        findViewById(R.id.btnTempPlus).setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("Температура +", null,
                        new String[]{"temp_up", "temp_plus", "plus", "+"}, true);
                return;
            }
            float cur = currentState.targetTempSet != null ? currentState.targetTempSet : 22.0f;
            climateController.setClimateTemp(cur + ChanganVehicleProperties.TEMP_STEP_C);
        });

        findViewById(R.id.btnFanMinus).setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("Вентилятор −", null,
                        new String[]{"fan_down", "fan_minus", "wind_down"}, true);
                return;
            }
            climateController.stepFanSpeed(false);
        });

        findViewById(R.id.btnFanPlus).setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("Вентилятор +", null,
                        new String[]{"fan_up", "fan_plus", "wind_up"}, true);
                return;
            }
            climateController.stepFanSpeed(true);
        });

        sbFanSpeed.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!isSyncingUi && fromUser) {
                    tvFanSpeed.setText("Вентилятор: " + progress + " (ACK: " + currentState.fanSpeedAck + ")");
                }
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (isSyncingUi) return;
                if (isCarServiceBlocked()) {
                    int prev = currentState.getEffectiveFanSpeed();
                    boolean up = seekBar.getProgress() >= prev;
                    boolean ok = dispatchFallbackClimate(
                            up ? "Вентилятор +" : "Вентилятор −",
                            null,
                            up ? new String[]{"fan_up", "fan_plus", "wind_up"} : new String[]{"fan_down", "fan_minus", "wind_down"},
                            true
                    );
                    if (!ok) {
                        renderClimateState(currentState);
                    }
                    return;
                }
                climateController.setFanSpeed(seekBar.getProgress());
            }
        });

        btnPower.setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("POWER", null, new String[]{"power", "выкл", "вкл", "off", "on"}, true);
                return;
            }
            climateController.setPower(!currentState.powerOn);
        });

        btnAc.setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("A/C", null, new String[]{"a/c", "ac", "кондиц"}, true);
                return;
            }
            climateController.setAc(!currentState.acOn);
        });

        btnAuto.setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("AUTO", null, new String[]{"auto", "авто"}, true);
                return;
            }
            climateController.setAuto(!currentState.autoOn);
        });

        btnRecirc.setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("Рециркуляция", null, new String[]{"recirc", "рецирк", "циркул", "loop"}, true);
                return;
            }
            climateController.setRecirc(!currentState.recircOn);
        });

        btnDirDefrost.setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("Обдув лоб. (MAX)", null, new String[]{"defrost", "front_defrost", "лоб"}, true);
                return;
            }
            climateController.setMaxFrontDefrost(!currentState.frontDefrostOn);
        });

        btnDirFace.setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("Лицо", null, new String[]{"face", "лицо"}, true);
                return;
            }
            climateController.setFanDirection(ChanganVehicleProperties.FAN_DIR_FACE);
        });

        btnDirFaceFloor.setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("Лицо+Ноги", null, new String[]{"face_floor", "лицо+ноги"}, true);
                return;
            }
            climateController.setFanDirection(ChanganVehicleProperties.FAN_DIR_FACE_FLOOR);
        });

        btnDirFloor.setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("Ноги", null, new String[]{"floor", "foot", "ноги"}, true);
                return;
            }
            climateController.setFanDirection(ChanganVehicleProperties.FAN_DIR_FLOOR);
        });

        btnDirDefrostFloor.setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("Лоб+Ноги", null, new String[]{"defrost_floor", "лоб+ноги"}, true);
                return;
            }
            climateController.setFanDirection(ChanganVehicleProperties.FAN_DIR_DEFROST_FLOOR);
        });

        if (btnOpenRearTab != null) {
            btnOpenRearTab.setOnClickListener(v -> selectTab(true));
        }

        findViewById(R.id.btnWheelMinus).setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("Подогрев руля",
                        new String[]{"Сиденья", "Сиденье", "Seats", "Seat"},
                        new String[]{"steering", "wheel", "руль"}, true);
                return;
            }
            climateController.setSteeringWheelHeat(currentState.steeringWheelHeat - 1);
        });

        findViewById(R.id.btnWheelPlus).setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                dispatchFallbackClimate("Подогрев руля",
                        new String[]{"Сиденья", "Сиденье", "Seats", "Seat"},
                        new String[]{"steering", "wheel", "руль"}, true);
                return;
            }
            climateController.setSteeringWheelHeat(currentState.steeringWheelHeat + 1);
        });
    }

    private void bindRearDefrostTabActions() {
        if (btnTabClimate != null) {
            btnTabClimate.setOnClickListener(v -> selectTab(false));
        }
        if (btnTabRearDefrost != null) {
            btnTabRearDefrost.setOnClickListener(v -> selectTab(true));
        }
        if (btnRearManualToggle != null) {
            btnRearManualToggle.setOnClickListener(v -> {
                if (isCarServiceBlocked()) {
                    dispatchFallbackClimate("Заднее и зеркала", null, new String[]{"rear_defrost", "задн", "mirror"}, true);
                    return;
                }
                if (climateController != null) {
                    climateController.setRearDefrost(!currentState.rearDefrostOn);
                }
            });
        }
        if (btnRearAutoToggle != null) {
            btnRearAutoToggle.setOnClickListener(v -> {
                boolean current = prefs.getBoolean(ChanganClimateController.PREF_REAR_AUTO_ENABLED, true);
                boolean next = !current;
                if (climateController != null) {
                    climateController.setRearAutoEnabled(next);
                } else {
                    prefs.edit().putBoolean(ChanganClimateController.PREF_REAR_AUTO_ENABLED, next).apply();
                }
                updateRearDefrostTabUi(currentState);
            });
        }
        View.OnClickListener timerClick = v -> {
            int mins = 10;
            if (v.getId() == R.id.btnRearTimer5) {
                mins = 5;
            } else if (v.getId() == R.id.btnRearTimer15) {
                mins = 15;
            }
            if (climateController != null) {
                climateController.setRearTimerMinutes(mins);
            } else {
                prefs.edit().putInt(ChanganClimateController.PREF_REAR_TIMER_MINUTES, mins).apply();
            }
            updateRearDefrostTabUi(currentState);
        };
        if (btnRearTimer5 != null) btnRearTimer5.setOnClickListener(timerClick);
        if (btnRearTimer10 != null) btnRearTimer10.setOnClickListener(timerClick);
        if (btnRearTimer15 != null) btnRearTimer15.setOnClickListener(timerClick);
    }

    private void selectTab(boolean rearTab) {
        showingRearTab = rearTab;
        if (layoutTabClimate != null) {
            layoutTabClimate.setVisibility(rearTab ? View.GONE : View.VISIBLE);
        }
        if (layoutTabRearDefrost != null) {
            layoutTabRearDefrost.setVisibility(rearTab ? View.VISIBLE : View.GONE);
        }
        if (btnTabClimate != null) {
            styleToggleButton(btnTabClimate, !rearTab, "#7AE0C4", "#15171D");
        }
        if (btnTabRearDefrost != null) {
            styleToggleButton(
                    btnTabRearDefrost,
                    rearTab,
                    currentState != null && currentState.rearDefrostOn ? "#FF3B30" : "#7AE0C4",
                    currentState != null && currentState.rearDefrostOn ? "#FFFFFF" : "#15171D"
            );
        }
        updateRearDefrostTabUi(currentState);
    }

    private void updateRearDefrostTabUi(ClimateState state) {
        if (state == null) return;
        boolean on = state.rearDefrostOn;

        if (viewRearDefrostGraphic != null) {
            viewRearDefrostGraphic.setHeatingActive(on);
        }
        if (tvRearDefrostStatus != null) {
            tvRearDefrostStatus.setText(on ? "Обогрев ВКЛЮЧЁН" : "Обогрев ВЫКЛЮЧЕН");
            tvRearDefrostStatus.setTextColor(Color.parseColor(on ? "#FF5247" : "#8C93A2"));
        }
        if (btnRearManualToggle != null) {
            btnRearManualToggle.setText(on ? "ВЫКЛЮЧИТЬ ОБОГРЕВ" : "ВКЛЮЧИТЬ ОБОГРЕВ");
            btnRearManualToggle.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor(on ? "#C62828" : "#2E7D32")));
            btnRearManualToggle.setTextColor(Color.WHITE);
        }
        if (btnOpenRearTab != null) {
            btnOpenRearTab.setText(on ? "ЗАДНЕЕ И ЗЕРКАЛА: ВКЛ →" : "ЗАДНЕЕ СТЕКЛО И ЗЕРКАЛА →");
            styleToggleButton(btnOpenRearTab, on, "#FF3B30", "#FFFFFF");
        }
        if (btnTabRearDefrost != null && showingRearTab) {
            styleToggleButton(btnTabRearDefrost, true, on ? "#FF3B30" : "#7AE0C4", on ? "#FFFFFF" : "#15171D");
        }

        boolean autoEnabled = prefs.getBoolean(ChanganClimateController.PREF_REAR_AUTO_ENABLED, true);
        if (btnRearAutoToggle != null) {
            btnRearAutoToggle.setText(autoEnabled ? "АВТОМАТИЧЕСКИЙ ЗАПУСК: ВКЛ" : "АВТОМАТИЧЕСКИЙ ЗАПУСК: ВЫКЛ");
            btnRearAutoToggle.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor(autoEnabled ? "#1F473E" : "#232732")));
            btnRearAutoToggle.setTextColor(Color.parseColor(autoEnabled ? "#7AE0C4" : "#9AA0AC"));
        }

        int mins = climateController != null
                ? climateController.getRearTimerMinutes()
                : prefs.getInt(ChanganClimateController.PREF_REAR_TIMER_MINUTES, ChanganClimateController.DEFAULT_REAR_TIMER_MINUTES);
        if (btnRearTimer5 != null) styleToggleButton(btnRearTimer5, mins == 5, "#7AE0C4", "#15171D");
        if (btnRearTimer10 != null) styleToggleButton(btnRearTimer10, mins == 10, "#7AE0C4", "#15171D");
        if (btnRearTimer15 != null) styleToggleButton(btnRearTimer15, mins == 15, "#7AE0C4", "#15171D");

        if (tvRearAutoDiag != null) {
            String diag = state.rearAutoHeatDiag;
            if (diag == null || diag.isEmpty()) {
                diag = autoEnabled
                        ? "Ожидание: генератор (0x21400fa3 = 2) и улица < -3°C"
                        : "Автоматический запуск выключен пользователем";
            }
            tvRearAutoDiag.setText(diag);
            tvRearAutoDiag.setTextColor(Color.parseColor(
                    state.rearAutoHeatTriggered || on ? "#7AE0C4" : (autoEnabled ? "#8C93A2" : "#FFB74D")
            ));
        }

        updateRearDefrostCountdownUi();
    }

    private void updateRearDefrostCountdownUi() {
        if (tvRearDefrostCountdown == null) return;
        if (currentState != null && currentState.rearDefrostOn && climateController != null) {
            long remMs = climateController.getRearRemainingMs();
            if (remMs > 0L) {
                long totalSec = (remMs + 999L) / 1000L;
                long mm = totalSec / 60L;
                long ss = totalSec % 60L;
                tvRearDefrostCountdown.setText(String.format(java.util.Locale.US, "Осталось: %02d:%02d", mm, ss));
                tvRearDefrostCountdown.setTextColor(Color.parseColor("#FF6961"));
                return;
            }
        }
        tvRearDefrostCountdown.setText("Осталось: --:--");
        tvRearDefrostCountdown.setTextColor(Color.parseColor("#9AA0AC"));
    }

    private void bindSeatActions() {
        sbDriver.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!isSyncingUi && fromUser) {
                    updateDriverVisual(progress, getDisplayedVent(true));
                }
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (!isSyncingUi) {
                    if (applyDriverSeatHeat(seekBar.getProgress())) {
                        scheduleAutoOff();
                    }
                }
            }
        });

        sbPassenger.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!isSyncingUi && fromUser) {
                    updatePassengerVisual(progress, getDisplayedVent(false));
                }
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (!isSyncingUi) {
                    if (applyPassengerSeatHeat(seekBar.getProgress())) {
                        scheduleAutoOff();
                    }
                }
            }
        });

        sbDriverVent.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!isSyncingUi && fromUser) {
                    updateDriverVisual(getDisplayedHeat(true), progress);
                }
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (!isSyncingUi) {
                    applyDriverSeatVent(seekBar.getProgress());
                }
            }
        });

        sbPassengerVent.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!isSyncingUi && fromUser) {
                    updatePassengerVisual(getDisplayedHeat(false), progress);
                }
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (!isSyncingUi) {
                    applyPassengerSeatVent(seekBar.getProgress());
                }
            }
        });

        findViewById(R.id.btnDriverMax).setOnClickListener(v -> {
            if (applyDriverSeatHeat(3)) {
                scheduleAutoOff();
            }
        });

        findViewById(R.id.btnPassengerMax).setOnClickListener(v -> {
            if (applyPassengerSeatHeat(3)) {
                scheduleAutoOff();
            }
        });

        findViewById(R.id.btnTurnOnAllMax).setOnClickListener(v -> {
            if (isCarServiceBlocked()) {
                int curD = prefs.getInt("driver_level", 0);
                int curP = prefs.getInt("passenger_level", 0);
                int tapsD = computeTaps(curD, 3, true);
                int tapsP = computeTaps(curP, 3, true);
                if (!dispatchFallbackSeat(false, SeatAccessibilityService.ZONE_BOTH, tapsD, tapsP)) {
                    return;
                }
                prefs.edit().putInt("driver_level", 3).putInt("passenger_level", 3).apply();
                renderClimateState(currentState);
            } else {
                prefs.edit().putInt("driver_level", 3).putInt("passenger_level", 3).apply();
                climateController.setSeatHeat(ChanganVehicleProperties.AREA_DRIVER, 3);
                climateController.setSeatHeat(ChanganVehicleProperties.AREA_PASSENGER, 3);
            }
            scheduleAutoOff();
            Toast.makeText(this, "Передние сиденья включены на максимум (3)", Toast.LENGTH_SHORT).show();
        });

        findViewById(R.id.btnTurnOffAll).setOnClickListener(v -> {
            if (turnOffRunnable != null) timerHandler.removeCallbacks(turnOffRunnable);
            if (isCarServiceBlocked()) {
                int curD = prefs.getInt("driver_level", 0);
                int curP = prefs.getInt("passenger_level", 0);
                int tapsD = computeTaps(curD, 0, true);
                int tapsP = computeTaps(curP, 0, true);
                if (!dispatchFallbackSeat(false, SeatAccessibilityService.ZONE_BOTH, tapsD, tapsP)) {
                    return;
                }
                prefs.edit()
                        .putInt("driver_level", 0)
                        .putInt("passenger_level", 0)
                        .putInt("driver_vent", 0)
                        .putInt("passenger_vent", 0)
                        .apply();
                renderClimateState(currentState);
            } else {
                prefs.edit()
                        .putInt("driver_level", 0)
                        .putInt("passenger_level", 0)
                        .putInt("driver_vent", 0)
                        .putInt("passenger_vent", 0)
                        .apply();
                climateController.turnOffAllSeats();
                climateController.setSeatVent(ChanganVehicleProperties.AREA_DRIVER, 0);
                climateController.setSeatVent(ChanganVehicleProperties.AREA_PASSENGER, 0);
            }
            Toast.makeText(this, "Передние сиденья и вентиляция выключены", Toast.LENGTH_SHORT).show();
        });

        if (rowFloatingToggle != null) {
            rowFloatingToggle.setOnClickListener(v -> handleFloatingRowClick());
        }
        if (swFloating != null) {
            swFloating.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (!isSyncingFloatingSwitch) {
                    applyFloatingToggle(isChecked);
                }
            });
        }
        if (btnBackgroundSettings != null) {
            btnBackgroundSettings.setOnClickListener(v -> openBackgroundAutostartSettings());
        }

        btnCheckUpdate.setText(OtaUpdater.formatButtonLabel(this));
        btnCheckUpdate.setOnClickListener(v -> {
            if (OtaUpdater.getManifestUrl(this).isEmpty()) {
                OtaUpdater.showSiteUrlDialog(this, () -> {
                    btnCheckUpdate.setText(OtaUpdater.formatButtonLabel(this));
                    if (!OtaUpdater.getManifestUrl(this).isEmpty()) {
                        OtaUpdater.checkForUpdate(this, true);
                    }
                });
            } else {
                OtaUpdater.checkForUpdate(this, true);
            }
        });
        btnCheckUpdate.setOnLongClickListener(v -> {
            OtaUpdater.showSiteUrlDialog(this, () -> btnCheckUpdate.setText(OtaUpdater.formatButtonLabel(this)));
            return true;
        });

        if (btnChangelog != null) {
            btnChangelog.setOnClickListener(v -> AppChangelog.showDialog(this, false));
        }
        if (btnPassengerDiag != null) {
            btnPassengerDiag.setOnClickListener(v -> showPassengerSensorDiagDialog());
        }
        if (tvPassengerOccupancy != null) {
            tvPassengerOccupancy.setOnClickListener(v -> showPassengerSensorDiagDialog());
        }
    }

    private boolean applyDriverSeatHeat(int target) {
        if (isCarServiceBlocked()) {
            int cur = prefs.getInt("driver_level", 0);
            int taps = computeTaps(cur, target, true);
            if (!dispatchFallbackSeat(false, SeatAccessibilityService.ZONE_DRIVER, taps, 0)) {
                return false;
            }
            prefs.edit().putInt("driver_level", target).apply();
            updateDriverVisual(target, getDisplayedVent(true));
            return true;
        }
        prefs.edit().putInt("driver_level", target).apply();
        climateController.setSeatHeat(ChanganVehicleProperties.AREA_DRIVER, target);
        return true;
    }

    private boolean applyPassengerSeatHeat(int target) {
        if (isCarServiceBlocked()) {
            int cur = prefs.getInt("passenger_level", 0);
            int taps = computeTaps(cur, target, true);
            if (!dispatchFallbackSeat(false, SeatAccessibilityService.ZONE_PASSENGER, 0, taps)) {
                return false;
            }
            prefs.edit().putInt("passenger_level", target).apply();
            updatePassengerVisual(target, getDisplayedVent(false));
            return true;
        }
        prefs.edit().putInt("passenger_level", target).apply();
        climateController.setSeatHeat(ChanganVehicleProperties.AREA_PASSENGER, target);
        return true;
    }

    private void applyDriverSeatVent(int target) {
        if (isCarServiceBlocked()) {
            int cur = prefs.getInt("driver_vent", 0);
            int taps = computeTaps(cur, target, true);
            if (!dispatchFallbackSeat(true, SeatAccessibilityService.ZONE_DRIVER, taps, 0)) {
                return;
            }
            prefs.edit().putInt("driver_vent", target).apply();
            updateDriverVisual(getDisplayedHeat(true), target);
            return;
        }
        prefs.edit().putInt("driver_vent", target).apply();
        climateController.setSeatVent(ChanganVehicleProperties.AREA_DRIVER, target);
    }

    private void applyPassengerSeatVent(int target) {
        if (isCarServiceBlocked()) {
            int cur = prefs.getInt("passenger_vent", 0);
            int taps = computeTaps(cur, target, true);
            if (!dispatchFallbackSeat(true, SeatAccessibilityService.ZONE_PASSENGER, 0, taps)) {
                return;
            }
            prefs.edit().putInt("passenger_vent", target).apply();
            updatePassengerVisual(getDisplayedHeat(false), target);
            return;
        }
        prefs.edit().putInt("passenger_vent", target).apply();
        climateController.setSeatVent(ChanganVehicleProperties.AREA_PASSENGER, target);
    }

    private boolean isCarServiceBlocked() {
        return currentState.connectionStatus == ClimateState.ConnectionStatus.SECURITY_ERROR
                || currentState.connectionStatus == ClimateState.ConnectionStatus.UNAVAILABLE;
    }

    private boolean dispatchFallbackClimate(String label, String[] tabKeywords, String[] nodeKeywords, boolean returnBack) {
        SeatAccessibilityService svc = SeatAccessibilityService.getInstance();
        if (svc == null) {
            tvLastEvent.setText("Дублёр выкл: включите «Спецвозможности» для команды «" + label + "»");
            Toast.makeText(
                    this,
                    "Нет root-прав CarService. Включите «Спецвозможности -> UNI-S Климат (Дублёр)»",
                    Toast.LENGTH_LONG
            ).show();
            return false;
        }
        svc.triggerClimateAction(label, tabKeywords, nodeKeywords, returnBack);
        tvLastEvent.setText("Дублёр: " + label + " (через штатный климат)");
        return true;
    }

    private boolean dispatchFallbackSeat(boolean isVent, int zone, int tapsDriver, int tapsPassenger) {
        SeatAccessibilityService svc = SeatAccessibilityService.getInstance();
        if (svc == null) {
            tvLastEvent.setText("Дублёр выкл: включите «Спецвозможности» для управления сиденьями");
            Toast.makeText(
                    this,
                    "Нет root-прав CarService. Включите «Спецвозможности -> UNI-S Климат (Дублёр)»",
                    Toast.LENGTH_LONG
            ).show();
            renderClimateState(currentState);
            return false;
        }
        if (tapsDriver > 0 || tapsPassenger > 0) {
            if (isVent) {
                svc.triggerSeatVent(zone, tapsDriver, tapsPassenger, true);
                tvLastEvent.setText("Дублёр: вентиляция сидений -> тапов Д:" + tapsDriver + " П:" + tapsPassenger);
            } else {
                svc.triggerSeatHeat(zone, tapsDriver, tapsPassenger, true);
                tvLastEvent.setText("Дублёр: подогрев сидений -> тапов Д:" + tapsDriver + " П:" + tapsPassenger);
            }
        }
        return true;
    }

    private void showClimateMapDialog() {
        String dump = SeatAccessibilityService.getLastWindowDump();
        ScrollView sv = new ScrollView(this);
        sv.setPadding(24, 16, 24, 16);
        TextView tv = new TextView(this);
        tv.setText(dump);
        tv.setTextSize(12f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextColor(Color.parseColor("#D0D5DF"));
        sv.addView(tv);

        new AlertDialog.Builder(this)
                .setTitle("Карта элементов штатного климата")
                .setView(sv)
                .setPositiveButton("Копировать", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("ClimateMap", dump));
                        Toast.makeText(this, "Карта климата скопирована", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("Открыть климат", (d, w) ->
                        ChanganClimateController.openStockClimateDeepLink(this))
                .setNegativeButton("Закрыть", null)
                .show();
    }

    private int getDisplayedHeat(boolean isDriver) {
        if (currentState.connectionStatus == ClimateState.ConnectionStatus.CONNECTED) {
            return isDriver ? currentState.driverSeatHeat : currentState.passengerSeatHeat;
        }
        return prefs.getInt(isDriver ? "driver_level" : "passenger_level", 0);
    }

    private int getDisplayedVent(boolean isDriver) {
        if (currentState.connectionStatus == ClimateState.ConnectionStatus.CONNECTED) {
            return isDriver ? currentState.driverSeatVent : currentState.passengerSeatVent;
        }
        return prefs.getInt(isDriver ? "driver_vent" : "passenger_vent", 0);
    }

    private void renderClimateState(ClimateState state) {
        currentState = state;
        isSyncingUi = true;
        try {
            boolean accessibilityReady = SeatAccessibilityService.isConnected();
            switch (state.connectionStatus) {
                case CONNECTED:
                    tvStatus.setText(state.canSensorsActive
                            ? "CarService: Подключён · CAN активен"
                            : "CarService: Подключён · Стенд (датчики 255)");
                    tvStatus.setTextColor(Color.parseColor("#7AE0C4"));
                    bannerFallback.setVisibility(View.GONE);
                    break;
                case SECURITY_ERROR:
                    if (accessibilityReady) {
                        tvStatus.setText("Режим дублёра (Спецвозможности ВКЛ) · без root");
                        tvStatus.setTextColor(Color.parseColor("#7AE0C4"));
                        tvFallbackReason.setText("Прямой доступ к CarService закрыт прошивкой, но служба дублёра активна. "
                                + "Нажатия передаются в штатный климат.");
                        bannerFallback.setBackgroundColor(Color.parseColor("#132521"));
                        btnEnableAccessibility.setText("Дублёр: ВКЛ");
                        btnEnableAccessibility.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#1F473E")));
                        btnEnableAccessibility.setTextColor(Color.parseColor("#7AE0C4"));
                    } else {
                        tvStatus.setText("CarService: SecurityException · Включите Спецвозможности");
                        tvStatus.setTextColor(Color.parseColor("#FF7043"));
                        tvFallbackReason.setText("Прошивка блокирует прямое чтение/запись CAN без root. "
                                + "Нажмите «Спецвозможности» -> включите «UNI-S Климат (Дублёр)».");
                        bannerFallback.setBackgroundColor(Color.parseColor("#261A16"));
                        btnEnableAccessibility.setText("Спецвозможности");
                        btnEnableAccessibility.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#E64A19")));
                        btnEnableAccessibility.setTextColor(Color.parseColor("#FFFFFF"));
                    }
                    bannerFallback.setVisibility(View.VISIBLE);
                    break;
                case UNAVAILABLE:
                    tvStatus.setText("CarService: Недоступен на этом устройстве");
                    tvStatus.setTextColor(Color.parseColor("#FFB74D"));
                    tvFallbackReason.setText(accessibilityReady
                            ? "CarService недоступен, активен режим дублёра через штатный климат."
                            : state.statusMessage + ". Включите «Спецвозможности» или нажмите «Штатный климат».");
                    bannerFallback.setVisibility(View.VISIBLE);
                    break;
                case CONNECTING:
                    tvStatus.setText("CarService: Подключение...");
                    tvStatus.setTextColor(Color.parseColor("#FFB74D"));
                    bannerFallback.setVisibility(View.GONE);
                    break;
                default:
                    tvStatus.setText("CarService: Отключён");
                    tvStatus.setTextColor(Color.parseColor("#8C93A2"));
                    bannerFallback.setVisibility(View.GONE);
                    break;
            }

            tvSensorsTemp.setText("Салон: "
                    + ChanganVehicleProperties.formatSensorTemp(state.cabinTemp)
                    + "  ·  Улица: "
                    + ChanganVehicleProperties.formatSensorTemp(state.getEffectiveOutsideTemp()));

            if (tvEngineStatus != null) {
                tvEngineStatus.setText(ChanganVehicleProperties.formatEngineStatusLabel(state.engineStatus));
                tvEngineStatus.setTextColor(Color.parseColor(
                        state.engineStatus == null
                                ? "#8C93A2"
                                : (state.isEngineRunning() ? "#7AE0C4" : "#FFB74D")
                ));
            }
            if (tvEngineStatusRaw != null) {
                if (state.engineStatus != null) {
                    tvEngineStatusRaw.setText("0x21400fa3: " + state.engineStatus);
                } else if (state.engineStatusDiag != null && !state.engineStatusDiag.isEmpty()) {
                    tvEngineStatusRaw.setText(state.engineStatusDiag);
                } else {
                    tvEngineStatusRaw.setText("0x21400fa3: --");
                }
            }

            tvAirQuality.setText("Мотор: "
                    + ChanganVehicleProperties.formatTempInt(state.coolantTemp)
                    + "  ·  Воздух (салон / улица): "
                    + ChanganVehicleProperties.formatAirQuality(state.airQualityIn)
                    + " / "
                    + ChanganVehicleProperties.formatAirQuality(state.airQualityOut));

            if (tvDriverAutoHeat != null) {
                String dDiag = state.driverAutoHeatDiag;
                if (dDiag == null || dDiag.isEmpty()) {
                    dDiag = "ожидание температуры салона...";
                }
                tvDriverAutoHeat.setText("Водитель (при старте): " + dDiag);
                int dColor;
                if (state.driverAutoHeatTriggered) {
                    dColor = Color.parseColor("#7AE0C4");
                } else if (state.driverAutoHeatEvaluated || dDiag.contains("ВЫКЛ")) {
                    dColor = Color.parseColor("#FFB74D");
                } else {
                    dColor = Color.parseColor("#8C93A2");
                }
                tvDriverAutoHeat.setTextColor(dColor);
            }

            if (!handledDriverAutoOff && state.driverAutoHeatTriggered) {
                handledDriverAutoOff = true;
                scheduleAutoOff();
            }

            if (tvPassengerOccupancy != null) {
                String diagText = state.passengerDoorDiag;
                if (diagText == null || diagText.isEmpty()) {
                    diagText = "0x16400b00[4]: ожидание данных...";
                }
                tvPassengerOccupancy.setText("Дверь пассажира: " + diagText);
                int colorHex;
                if (state.passengerAutoHeatTriggered || state.passengerDoorCycleArmed) {
                    colorHex = Color.parseColor("#7AE0C4");
                } else if (diagText.contains("СТОП") || diagText.contains("нет в HAL") || diagText.contains("нет прав")) {
                    colorHex = Color.parseColor("#FFB74D");
                } else {
                    colorHex = Color.parseColor("#8C93A2");
                }
                tvPassengerOccupancy.setTextColor(colorHex);
            }

            if (!handledPassengerAutoOff && state.passengerAutoHeatTriggered) {
                handledPassengerAutoOff = true;
                scheduleAutoOff();
            }

            if (isCarServiceBlocked() && accessibilityReady) {
                tvLastEvent.setText("Дублёр: " + SeatAccessibilityService.getLastActionLog());
            } else {
                tvLastEvent.setText("HAL: " + state.lastEventLog);
            }

            tvTempSet.setText(ChanganVehicleProperties.formatTempSet(state.targetTempSet));

            int fanDisplay = state.getEffectiveFanSpeed();
            tvFanSpeed.setText(fanDisplay != state.fanSpeedAck
                    ? "Вентилятор: " + fanDisplay + " -> ACK: " + state.fanSpeedAck
                    : "Вентилятор: " + fanDisplay + " (ACK: " + state.fanSpeedAck + ")");
            sbFanSpeed.setProgress(fanDisplay);

            tvWheelHeat.setText("Руль: " + (state.steeringWheelHeat > 0 ? "+" + state.steeringWheelHeat : state.steeringWheelHeat));

            styleToggleButton(btnPower, state.powerOn, "#7AE0C4", "#15171D");
            styleToggleButton(btnAuto, state.autoOn, "#7AE0C4", "#15171D");
            styleToggleButton(btnAc, state.acOn, "#42A5F5", "#FFFFFF");
            styleToggleButton(btnRecirc, state.recircOn, "#FFB74D", "#15171D");

            styleToggleButton(btnDirDefrost, state.frontDefrostOn || state.fanDirection == ChanganVehicleProperties.FAN_DIR_DEFROST, "#7AE0C4", "#15171D");
            styleToggleButton(btnDirFace, state.fanDirection == ChanganVehicleProperties.FAN_DIR_FACE, "#7AE0C4", "#15171D");
            styleToggleButton(btnDirFaceFloor, state.fanDirection == ChanganVehicleProperties.FAN_DIR_FACE_FLOOR, "#7AE0C4", "#15171D");
            styleToggleButton(btnDirFloor, state.fanDirection == ChanganVehicleProperties.FAN_DIR_FLOOR, "#7AE0C4", "#15171D");
            styleToggleButton(btnDirDefrostFloor, state.fanDirection == ChanganVehicleProperties.FAN_DIR_DEFROST_FLOOR, "#7AE0C4", "#15171D");

            updateRearDefrostTabUi(state);

            int driverHeat = getDisplayedHeat(true);
            int passengerHeat = getDisplayedHeat(false);
            int driverVent = getDisplayedVent(true);
            int passengerVent = getDisplayedVent(false);

            sbDriver.setProgress(driverHeat);
            sbPassenger.setProgress(passengerHeat);
            sbDriverVent.setProgress(driverVent);
            sbPassengerVent.setProgress(passengerVent);

            updateDriverVisual(driverHeat, driverVent);
            updatePassengerVisual(passengerHeat, passengerVent);
            updateFloatingSwitchUi();
        } catch (Throwable t) {
            SeatHeaterApp.saveCrashTrace(getApplication(), "renderClimateState", t);
        } finally {
            isSyncingUi = false;
        }
    }

    private void styleToggleButton(Button btn, boolean active, String activeBgHex, String activeTextHex) {
        if (active) {
            btn.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor(activeBgHex)));
            btn.setTextColor(Color.parseColor(activeTextHex));
        } else {
            btn.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#232732")));
            btn.setTextColor(Color.parseColor("#D0D5DF"));
        }
    }

    private void initSavedSettings() {
        swAutoStart.setChecked(prefs.getBoolean("auto_start", true));
        swAutoStart.setOnCheckedChangeListener((buttonView, isChecked) -> {
            prefs.edit().putBoolean("auto_start", isChecked).apply();
            if (climateController != null) {
                climateController.reevaluateAutoHeat();
            }
        });

        int threshold = prefs.getInt(
                ChanganClimateController.PREF_CABIN_TEMP_THRESHOLD,
                ChanganClimateController.DEFAULT_CABIN_THRESHOLD_C
        );
        int thresholdProgress = Math.max(0, Math.min(45, threshold + 10));
        sbTempThreshold.setProgress(thresholdProgress);
        updateThresholdLabel(threshold);
        sbTempThreshold.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int t = progress - 10;
                updateThresholdLabel(t);
                prefs.edit().putInt(ChanganClimateController.PREF_CABIN_TEMP_THRESHOLD, t).apply();
                if (fromUser && climateController != null) {
                    climateController.reevaluateAutoHeat();
                }
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        int autoLvl = Math.max(1, Math.min(3, prefs.getInt("auto_start_level", 3)));
        sbAutoLevel.setProgress(autoLvl - 1);
        updateAutoLevelLabel(autoLvl);
        sbAutoLevel.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int lvl = Math.max(1, Math.min(3, progress + 1));
                updateAutoLevelLabel(lvl);
                prefs.edit().putInt("auto_start_level", lvl).apply();
                if (fromUser && climateController != null) {
                    climateController.reevaluateAutoHeat();
                }
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        int savedTimerIdx = Math.max(0, Math.min(timerOptions.length - 1, prefs.getInt("timer_idx", 3)));
        sbTimer.setProgress(savedTimerIdx);
        updateTimerLabel(timerOptions[savedTimerIdx]);
        sbTimer.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int idx = Math.max(0, Math.min(timerOptions.length - 1, progress));
                int mins = timerOptions[idx];
                updateTimerLabel(mins);
                prefs.edit().putInt("timer_idx", idx).putInt("timer_minutes", mins).apply();
                scheduleAutoOff();
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
    }

    private void updateDriverVisual(int heat, int vent) {
        updateSeatVisual(
                ivDriverHeatWaves,
                vDriverBar1,
                vDriverBar2,
                vDriverBar3,
                tvDriverLevel,
                tvDriverVentLevel,
                heat,
                vent
        );
    }

    private void updatePassengerVisual(int heat, int vent) {
        updateSeatVisual(
                ivPassengerHeatWaves,
                vPassengerBar1,
                vPassengerBar2,
                vPassengerBar3,
                tvPassengerLevel,
                tvPassengerVentLevel,
                heat,
                vent
        );
    }

    private void updateSeatVisual(
            ImageView waves,
            View bar1,
            View bar2,
            View bar3,
            TextView heatLabel,
            TextView ventLabel,
            int heat,
            int vent
    ) {
        int waveColor;
        float waveAlpha;
        int labelColor;
        String heatText;

        switch (heat) {
            case 1:
                waveColor = Color.parseColor("#FF9E44");
                waveAlpha = 0.85f;
                labelColor = Color.parseColor("#FF9E44");
                heatText = "Подогрев: Ур. 1 (Слабый)";
                break;
            case 2:
                waveColor = Color.parseColor("#FF6D3B");
                waveAlpha = 0.95f;
                labelColor = Color.parseColor("#FF6D3B");
                heatText = "Подогрев: Ур. 2 (Средний)";
                break;
            case 3:
                waveColor = Color.parseColor("#FF3D28");
                waveAlpha = 1.0f;
                labelColor = Color.parseColor("#FF4530");
                heatText = "Подогрев: Ур. 3 (Максимум)";
                break;
            default:
                if (vent > 0) {
                    waveColor = Color.parseColor("#42A5F5");
                    waveAlpha = 0.85f;
                } else {
                    waveColor = Color.parseColor("#6D7380");
                    waveAlpha = 0.40f;
                }
                labelColor = Color.parseColor("#8C93A2");
                heatText = "Подогрев: Выкл (0)";
                break;
        }

        waves.setColorFilter(waveColor);
        waves.setAlpha(waveAlpha);
        heatLabel.setText(heatText);
        heatLabel.setTextColor(labelColor);

        if (vent > 0) {
            ventLabel.setText("Вентиляция: Ур. " + vent);
            ventLabel.setTextColor(Color.parseColor("#42A5F5"));
        } else {
            ventLabel.setText("Вентиляция: Выкл (0)");
            ventLabel.setTextColor(Color.parseColor("#8C93A2"));
        }

        int barLevel = heat > 0 ? heat : vent;
        int activeBar = heat > 0 ? Color.parseColor("#FF4530") : Color.parseColor("#42A5F5");
        int inactiveBar = Color.parseColor("#2E323E");
        bar1.setBackgroundColor(barLevel >= 1 ? activeBar : inactiveBar);
        bar2.setBackgroundColor(barLevel >= 2 ? activeBar : inactiveBar);
        bar3.setBackgroundColor(barLevel >= 3 ? activeBar : inactiveBar);
    }

    private void updateThresholdLabel(int threshold) {
        String sign = threshold > 0 ? "+" + threshold : String.valueOf(threshold);
        tvTempThreshold.setText("Порог температуры в салоне: ≤ " + sign + " °C");
        if (swAutoStart != null) {
            swAutoStart.setText("Автозапуск подогрева (водитель при старте + пассажир по двери, салон ≤ " + sign + "°C)");
        }
    }

    private void updateAutoLevelLabel(int level) {
        String suffix = level == 1 ? "(Слабый)" : (level == 2 ? "(Средний)" : "(Максимум)");
        tvAutoLevel.setText("Уровень при автозапуске: " + level + " " + suffix);
    }

    private void updateTimerLabel(int mins) {
        tvTimer.setText(mins == 0 ? "Таймер автоотключения: Выкл" : "Таймер автоотключения: " + mins + " мин");
    }

    private void ensureFloatingServiceOnStartup() {
        boolean enabledPref = prefs.getBoolean(FloatingSeatService.PREF_FLOATING_ENABLED, true);
        boolean canDraw = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this);
        if (enabledPref && canDraw && !FloatingSeatService.isOverlayShowing()) {
            startFloatingOverlayService();
        }
    }

    private void startFloatingOverlayService() {
        Intent serviceIntent = new Intent(this, FloatingSeatService.class);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent);
            } else {
                startService(serviceIntent);
            }
        } catch (Throwable ignored) {
        }
    }

    private void handleFloatingRowClick() {
        boolean canDraw = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this);
        if (!canDraw) {
            applyFloatingToggle(true);
            return;
        }
        boolean currentlyActive = FloatingSeatService.isOverlayShowing();
        applyFloatingToggle(!currentlyActive);
    }

    private void applyFloatingToggle(boolean turnOn) {
        boolean canDraw = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this);
        if (!canDraw) {
            prefs.edit().putBoolean(FloatingSeatService.PREF_FLOATING_ENABLED, true).apply();
            updateFloatingSwitchUi();
            Intent intent = new Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())
            );
            startActivity(intent);
            Toast.makeText(this, "Разрешите показ поверх других окон", Toast.LENGTH_LONG).show();
            return;
        }

        prefs.edit().putBoolean(FloatingSeatService.PREF_FLOATING_ENABLED, turnOn).apply();
        if (turnOn) {
            startFloatingOverlayService();
            Toast.makeText(this, "Плавающая кнопка включена", Toast.LENGTH_SHORT).show();
            timerHandler.postDelayed(this::updateFloatingSwitchUi, 350L);
        } else {
            try {
                stopService(new Intent(this, FloatingSeatService.class));
            } catch (Throwable ignored) {
            }
            Toast.makeText(this, "Плавающая кнопка выключена", Toast.LENGTH_SHORT).show();
            timerHandler.postDelayed(this::updateFloatingSwitchUi, 150L);
        }
        updateFloatingSwitchUi();
    }

    private void updateFloatingSwitchUi() {
        if (tvFloatingStatus == null || swFloating == null) return;
        boolean canDraw = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this);
        boolean showing = FloatingSeatService.isOverlayShowing();

        isSyncingFloatingSwitch = true;
        try {
            if (!canDraw) {
                tvFloatingStatus.setText("Плавающая кнопка: нет разрешения");
                tvFloatingStatus.setTextColor(Color.parseColor("#FFB74D"));
                swFloating.setChecked(false);
                swFloating.setThumbTintList(ColorStateList.valueOf(Color.parseColor("#8C93A2")));
                swFloating.setTrackTintList(ColorStateList.valueOf(Color.parseColor("#2A2E39")));
            } else if (showing) {
                tvFloatingStatus.setText("Плавающая кнопка: активна (поверх окон)");
                tvFloatingStatus.setTextColor(Color.parseColor("#FFFFFF"));
                swFloating.setChecked(true);
                swFloating.setThumbTintList(ColorStateList.valueOf(Color.parseColor("#FF9800")));
                swFloating.setTrackTintList(ColorStateList.valueOf(Color.parseColor("#6E440E")));
            } else {
                tvFloatingStatus.setText("Плавающая кнопка: выключена");
                tvFloatingStatus.setTextColor(Color.parseColor("#D0D5DF"));
                swFloating.setChecked(false);
                swFloating.setThumbTintList(ColorStateList.valueOf(Color.parseColor("#8C93A2")));
                swFloating.setTrackTintList(ColorStateList.valueOf(Color.parseColor("#2A2E39")));
            }
        } finally {
            isSyncingFloatingSwitch = false;
        }
    }

    private void openBackgroundAutostartSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            Toast.makeText(this, "Разрешите работу в фоне и автозапуск для UNI-S Климат", Toast.LENGTH_LONG).show();
            return;
        } catch (Throwable ignored) {
        }
        try {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        } catch (Throwable t) {
            Toast.makeText(this, "Откройте Настройки -> Приложения -> UNI-S Климат", Toast.LENGTH_LONG).show();
        }
    }

    private void scheduleAutoOff() {
        if (turnOffRunnable != null) timerHandler.removeCallbacks(turnOffRunnable);
        int idx = Math.max(0, Math.min(timerOptions.length - 1, sbTimer.getProgress()));
        int mins = timerOptions[idx];
        boolean anyHeat = sbDriver.getProgress() > 0 || sbPassenger.getProgress() > 0;
        if (mins > 0 && anyHeat) {
            turnOffRunnable = () -> {
                if (isCarServiceBlocked()) {
                    int curD = prefs.getInt("driver_level", 0);
                    int curP = prefs.getInt("passenger_level", 0);
                    int tapsD = computeTaps(curD, 0, true);
                    int tapsP = computeTaps(curP, 0, true);
                    if (dispatchFallbackSeat(false, SeatAccessibilityService.ZONE_BOTH, tapsD, tapsP)) {
                        prefs.edit()
                                .putInt("driver_level", 0)
                                .putInt("passenger_level", 0)
                                .apply();
                        renderClimateState(currentState);
                    }
                } else {
                    prefs.edit()
                            .putInt("driver_level", 0)
                            .putInt("passenger_level", 0)
                            .apply();
                    climateController.turnOffAllSeats();
                }
            };
            timerHandler.postDelayed(turnOffRunnable, mins * 60 * 1000L);
        }
    }

    private void showPassengerSensorDiagDialog() {
        if (climateController == null) {
            Toast.makeText(this, "Контроллер климата не инициализирован", Toast.LENGTH_SHORT).show();
            return;
        }
        climateController.refreshPassengerSensorsOnly();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#11141C"));
        root.setPadding(24, 18, 24, 18);

        TextView tvSummary = new TextView(this);
        tvSummary.setTextColor(Color.parseColor("#D0D5DF"));
        tvSummary.setTextSize(12.5f);
        tvSummary.setTypeface(Typeface.MONOSPACE);
        tvSummary.setText(climateController.getPassengerDiagnosticsSummary());
        root.addView(tvSummary);

        TextView tvHint = new TextView(this);
        tvHint.setPadding(0, 14, 0, 10);
        tvHint.setTextColor(Color.parseColor("#9AA0AC"));
        tvHint.setTextSize(12f);
        tvHint.setText("Автоподогрев пассажира работает по датчику передней правой двери (0x16400b00, зона 4: 2=откр. → 1=закр. + 6 сек) при запущенном двигателе (0x21400fa3 == 2). Ниже можно сравнить снимки HAL:");
        root.addView(tvHint);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        Button btnStep1 = new Button(this);
        btnStep1.setText("1. Дверь закрыта");
        btnStep1.setTextSize(12f);
        btnStep1.setTextColor(Color.WHITE);
        btnStep1.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#232732")));
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp1.setMarginEnd(8);
        btnStep1.setLayoutParams(lp1);

        Button btnStep2 = new Button(this);
        btnStep2.setText("2. Найти изменения");
        btnStep2.setTextSize(12f);
        btnStep2.setTextColor(Color.parseColor("#15171D"));
        btnStep2.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#7AE0C4")));
        btnStep2.setEnabled(baselineHalSnapshot != null && !baselineHalSnapshot.isEmpty());
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp2.setMarginStart(8);
        btnStep2.setLayoutParams(lp2);

        btnRow.addView(btnStep1);
        btnRow.addView(btnStep2);
        root.addView(btnRow);

        TextView tvScanResult = new TextView(this);
        tvScanResult.setPadding(0, 14, 0, 8);
        tvScanResult.setTextColor(Color.parseColor("#FFB74D"));
        tvScanResult.setTextSize(12f);
        tvScanResult.setTypeface(Typeface.MONOSPACE);
        if (baselineHalSnapshot != null && !baselineHalSnapshot.isEmpty()) {
            tvScanResult.setText("Снимок 1 сохранён (" + baselineHalSnapshot.size()
                    + " свойств). Откройте дверь пассажира и нажмите «2. Найти изменения».");
        } else {
            tvScanResult.setText("Закройте дверь пассажира, затем нажмите «1. Дверь закрыта».");
        }
        root.addView(tvScanResult);

        ScrollView sv = new ScrollView(this);
        sv.addView(root);

        final StringBuilder lastReport = new StringBuilder(tvSummary.getText());

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Диагностика двигателя и двери")
                .setView(sv)
                .setPositiveButton("Копировать", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("PassengerDoorDiag", lastReport.toString()));
                        Toast.makeText(this, "Отчёт диагностики скопирован", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Закрыть", null)
                .create();

        btnStep1.setOnClickListener(v -> {
            btnStep1.setEnabled(false);
            tvScanResult.setText("Снимаем полный срез CarPropertyManager...");
            climateController.captureHalSnapshot((entries, error) -> {
                btnStep1.setEnabled(true);
                tvSummary.setText(climateController.getPassengerDiagnosticsSummary());
                if (error != null) {
                    tvScanResult.setText("Ошибка сканера: " + error);
                    lastReport.setLength(0);
                    lastReport.append(tvSummary.getText()).append("\n\n").append(tvScanResult.getText());
                    return;
                }
                Map<String, ChanganClimateController.HalPropertySnapshot> map = new LinkedHashMap<>();
                for (ChanganClimateController.HalPropertySnapshot s : entries) {
                    map.put(s.key(), s);
                }
                baselineHalSnapshot = map;
                btnStep2.setEnabled(true);
                tvScanResult.setTextColor(Color.parseColor("#7AE0C4"));
                tvScanResult.setText("Снимок 1 готов: " + map.size()
                        + " свойств.\nТеперь откройте дверь пассажира и нажмите «2. Найти изменения».");
                lastReport.setLength(0);
                lastReport.append(tvSummary.getText()).append("\n\n").append(tvScanResult.getText());
            });
        });

        btnStep2.setOnClickListener(v -> {
            if (baselineHalSnapshot == null || baselineHalSnapshot.isEmpty()) {
                Toast.makeText(this, "Сначала выполните шаг 1 (дверь закрыта)", Toast.LENGTH_SHORT).show();
                return;
            }
            btnStep2.setEnabled(false);
            tvScanResult.setText("Сравниваем текущие свойства HAL со снимком 1...");
            climateController.captureHalSnapshot((entries, error) -> {
                btnStep2.setEnabled(true);
                climateController.refreshPassengerSensorsOnly();
                tvSummary.setText(climateController.getPassengerDiagnosticsSummary());
                if (error != null) {
                    tvScanResult.setTextColor(Color.parseColor("#FF7043"));
                    tvScanResult.setText("Ошибка сканера: " + error);
                    return;
                }
                StringBuilder diffSb = new StringBuilder();
                int changesCount = 0;
                for (ChanganClimateController.HalPropertySnapshot cur : entries) {
                    ChanganClimateController.HalPropertySnapshot prev = baselineHalSnapshot.get(cur.key());
                    String prevVal = prev != null ? prev.valueStr : "нет";
                    boolean changed = prev == null || !prevVal.equals(cur.valueStr) || prev.status != cur.status;
                    if (!changed) continue;
                    changesCount++;
                    String propHex = ChanganVehicleProperties.hex(cur.propId);
                    long propUnsigned = cur.propId & 0xFFFFFFFFL;
                    diffSb.append(propHex).append(" (").append(propUnsigned).append(")")
                            .append(" Area=").append(cur.areaId)
                            .append(": ").append(prevVal).append(" -> ").append(cur.valueStr)
                            .append("\n");
                }
                if (changesCount == 0) {
                    tvScanResult.setTextColor(Color.parseColor("#FFB74D"));
                    tvScanResult.setText("Изменений между снимком 1 и 2 не обнаружено.");
                } else {
                    tvScanResult.setTextColor(Color.parseColor("#7AE0C4"));
                    tvScanResult.setText("Найдено изменений: " + changesCount + "\n" + diffSb);
                }
                lastReport.setLength(0);
                lastReport.append(tvSummary.getText()).append("\n\n").append(tvScanResult.getText());
            });
        });

        dialog.show();
    }
}
