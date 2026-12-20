package com.changan.seatheater;

public class ClimateState {
    public enum ConnectionStatus {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
        SECURITY_ERROR,
        UNAVAILABLE
    }

    public ConnectionStatus connectionStatus = ConnectionStatus.DISCONNECTED;
    public String statusMessage = "Подключение к CarService...";
    public String lastEventLog = "Ожидание событий CarHvacManager";
    public boolean canSensorsActive = false;

    // Датчики (null означает 255 / нет данных на столе)
    public Float cabinTemp = null;
    public Float outsideTemp = null;
    public Integer coolantTemp = null;
    public Integer airQualityIn = null;
    public Integer airQualityOut = null;

    // Двигатель / генератор (0x21400fa3: 2 = запущен / зарядка идёт, 0/1 = заглушен)
    public Integer engineStatus = null;
    public String engineStatusDiag = "";

    // Передняя правая (пассажирская) дверь (0x16400b00, areaId = 4: 2 = открыта, 1 = закрыта)
    public Integer passengerDoorPos = null;
    public boolean passengerDoorCycleArmed = false;
    public boolean passengerAutoHeatTriggered = false;
    public String passengerDoorDiag = "";

    // Автоподогрев водителя при старте приложения (один раз за сессию при t салона <= порога)
    public boolean driverAutoHeatEvaluated = false;
    public boolean driverAutoHeatTriggered = false;
    public String driverAutoHeatDiag = "";

    // Основные режимы климата (1-зонный климат)
    public boolean powerOn = false;
    public boolean acOn = false;
    public boolean autoOn = false;
    public boolean recircOn = false;

    // Вентилятор и распределение
    public int fanSpeedTarget = 0;
    public int fanSpeedAck = 0;
    public long fanTargetLockUntilMs = 0L;
    public int fanDirection = ChanganVehicleProperties.FAN_DIR_FACE;

    // Целевая температура 1-зонного климата (Float)
    public Float targetTempSet = null;

    // Обдув лобового (MAX) и обогрев заднего стекла / зеркал
    public boolean frontDefrostOn = false;    // 0x15200507, area 0x75, Boolean (true=ВКЛ / false=ВЫКЛ)
    public boolean rearDefrostOn = false;     // 0x13400504, area 2, Int (1=ВКЛ / 0=ВЫКЛ)
    public boolean rearAutoHeatTriggered = false;
    public long rearDefrostEndTimeMs = 0L;    // SystemClock.elapsedRealtime() окончания таймера
    public String rearAutoHeatDiag = "";

    // Передние сиденья (водитель=1, передний пассажир=4)
    public int driverSeatHeat = 0;
    public int passengerSeatHeat = 0;
    public int driverSeatVent = 0;
    public int passengerSeatVent = 0;

    // Руль (-2..2)
    public int steeringWheelHeat = 0;

    public Float getEffectiveOutsideTemp() {
        return outsideTemp;
    }

    public boolean isEngineRunning() {
        return engineStatus != null && engineStatus == ChanganVehicleProperties.ENGINE_STATUS_RUNNING;
    }

    public int getEffectiveFanSpeed() {
        if (fanTargetLockUntilMs > System.currentTimeMillis()) {
            return fanSpeedTarget;
        }
        return fanSpeedAck >= 0 ? fanSpeedAck : fanSpeedTarget;
    }

    public boolean hasAnySeatHeatOn() {
        return driverSeatHeat > 0 || passengerSeatHeat > 0;
    }

    public ClimateState copy() {
        ClimateState c = new ClimateState();
        c.connectionStatus = this.connectionStatus;
        c.statusMessage = this.statusMessage;
        c.lastEventLog = this.lastEventLog;
        c.canSensorsActive = this.canSensorsActive;

        c.cabinTemp = this.cabinTemp;
        c.outsideTemp = this.outsideTemp;
        c.coolantTemp = this.coolantTemp;
        c.airQualityIn = this.airQualityIn;
        c.airQualityOut = this.airQualityOut;

        c.engineStatus = this.engineStatus;
        c.engineStatusDiag = this.engineStatusDiag;

        c.passengerDoorPos = this.passengerDoorPos;
        c.passengerDoorCycleArmed = this.passengerDoorCycleArmed;
        c.passengerAutoHeatTriggered = this.passengerAutoHeatTriggered;
        c.passengerDoorDiag = this.passengerDoorDiag;

        c.driverAutoHeatEvaluated = this.driverAutoHeatEvaluated;
        c.driverAutoHeatTriggered = this.driverAutoHeatTriggered;
        c.driverAutoHeatDiag = this.driverAutoHeatDiag;

        c.powerOn = this.powerOn;
        c.acOn = this.acOn;
        c.autoOn = this.autoOn;
        c.recircOn = this.recircOn;

        c.fanSpeedTarget = this.fanSpeedTarget;
        c.fanSpeedAck = this.fanSpeedAck;
        c.fanTargetLockUntilMs = this.fanTargetLockUntilMs;
        c.fanDirection = this.fanDirection;

        c.targetTempSet = this.targetTempSet;

        c.frontDefrostOn = this.frontDefrostOn;
        c.rearDefrostOn = this.rearDefrostOn;
        c.rearAutoHeatTriggered = this.rearAutoHeatTriggered;
        c.rearDefrostEndTimeMs = this.rearDefrostEndTimeMs;
        c.rearAutoHeatDiag = this.rearAutoHeatDiag;

        c.driverSeatHeat = this.driverSeatHeat;
        c.passengerSeatHeat = this.passengerSeatHeat;
        c.driverSeatVent = this.driverSeatVent;
        c.passengerSeatVent = this.passengerSeatVent;

        c.steeringWheelHeat = this.steeringWheelHeat;
        return c;
    }
}
