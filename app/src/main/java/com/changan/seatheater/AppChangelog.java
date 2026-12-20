package com.changan.seatheater;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

public final class AppChangelog {
    private static final String PREF_LAST_SEEN_VERSION = "last_seen_changelog_version";
    public static final int CURRENT_CHANGELOG_REV = 38;

    public static final class ReleaseEntry {
        public final String version;
        public final String title;
        public final String[] items;

        public ReleaseEntry(String version, String title, String[] items) {
            this.version = version;
            this.title = title;
            this.items = items;
        }
    }

    public static final ReleaseEntry[] ENTRIES = new ReleaseEntry[]{
            new ReleaseEntry(
                    "v3.8",
                    "Исправлена инверсия заднего стекла и параметры OTA",
                    new String[]{
                            "Исправлена логика обогрева заднего стекла и зеркал (0x13400504, Area 2): 2 = ВКЛ (нити горят красным), 1 или 0 = ВЫКЛ.",
                            "Таймер автозапуска и ручное управление теперь отправляют 2 для включения и 1 для выключения.",
                            "Повышен versionCode (38 локально / 400 + run_number в CI) и закреплён единый ключ подписи для debug и release сборок для бесшовного OTA-обновления."
                    }
            ),
            new ReleaseEntry(
                    "v3.7",
                    "Вкладка «Заднее стекло и зеркала», красные нити и автообогрев",
                    new String[]{
                            "Новая верхняя вкладка «Заднее стекло и зеркала» с наглядной схемой заднего стекла и зеркал (при включении нити загораются красным цветом и идёт обратный отсчёт таймера).",
                            "Автообогрев заднего стекла и зеркал (0x13400504, Area 2: 1=ВКЛ / 0=ВЫКЛ) срабатывает 1 раз за поездку, когда генератор даёт зарядку (0x21400fa3 == 2) и на улице ниже -3°C, с выбором таймера 5 / 10 / 15 мин (по умолчанию 10 мин).",
                            "Удалена неработающая кнопка «Подогрев лоб. (нити)» (0x21403456), оставлен рабочий «Обдув лоб. (MAX)» (0x15200507, Area 0x75).",
                            "Уточнён статус генератора без вольтажа: «Генератор: Зарядка идёт» или «Генератор: Нет зарядки (ДВС заглушен)»."
                    }
            ),
            new ReleaseEntry(
                    "v3.6",
                    "Автоподогрев по салону ≤ +20°C, инверсия обогрева и обдув лобового",
                    new String[]{
                            "Автоподогрев водителя при старте приложения — строго 1 раз за сессию, если температура в салоне ≤ +20°C (не сбрасывается при повороте экрана или сворачивании).",
                            "Автоподогрев пассажира по открытию/закрытию двери (0x16400b00, зона 4: 2→1 +6с) теперь также проверяет температуру в салоне ≤ +20°C.",
                            "Исправлена инверсия обогрева заднего стекла и зеркал (0x13400504, area 2: 1=ВКЛ / 2=ВЫКЛ) — синхронно со штатной кнопкой.",
                            "Обдув лобового стекла (0x13400504[1]) автоматически включает климат и вентилятор при нулевой скорости и имеет резерв через направление обдува (0x15400501).",
                            "Электрообогрев лобового стекла (0x21403456) автоматически определяет тип (Int / Boolean) и пробует зоны 0x1000000 / 0x0 / 0x1.",
                            "Добавлен бренд mbeast.ru в шапке и убрана лишняя кнопка «Очистить лаунчер»."
                    }
            ),
            new ReleaseEntry(
                    "v3.5",
                    "Подогрев лобового, реальный CAN и живой ползунок",
                    new String[]{
                            "Кнопка «ПОДОГРЕВ ЛОБ.» — электрообогрев лобового стекла нитями (0x21403456, 1=ВКЛ / 2=ВЫКЛ, Area 0x1000000), отдельно от воздушного обдува «ОБДУВ ЛОБ.» (0x13400504).",
                            "Синхронизация со штатным климатом в реальном времени — исправлен Proxy-колбэк CarHvacManager (hashCode/equals) и добавлена живая подкачка ACK/температуры: изменение скорости и градусов со штатных кнопок сразу видно в приложении.",
                            "Ползунок скорости вентилятора — при нажатии «−/+» и перетаскивании слайдер плавно двигается и больше не залипает на старом ACK.",
                            "Реальная температура мотора (0x21403200) — точная CAN-формула (raw * 0.75) - 48 (71°C вместо 119°C).",
                            "Кнопка «Очистить лаунчер» в шапке — выгружает из памяти только штатный лаунчер Changan и показывает освобождённую RAM.",
                            "Встроенный журнал «Что нового» — история обновлений всегда под рукой внутри приложения."
                    }
            ),
            new ReleaseEntry(
                    "v3.4",
                    "Управление по дампам car_log и OTA по воздуху",
                    new String[]{
                            "Скорость обдува (0x25401908 кодами 9/10) и сброс 0x15400514 = 0 при POWER OFF.",
                            "Температура климата 17.5 (LO) .. 32.5 (HI) через Area 0x1 и исправление свайпов SeekBar.",
                            "Датчики салона и улицы (0x2840191a по (raw * 0.5) - 40) + ожидание датчика при автозапуске сидений.",
                            "Режимы обдува 1..5 (5 = лоб.+ноги), MAX A/C, переключатели 2/1/3 и синхронизация табло 0x21401907.",
                            "Упрощённая плавающая кнопка ВКЛ/ВЫКЛ подогрева и обновление по воздуху (OTA) из GitHub Releases."
                    }
            )
    };

    private AppChangelog() {
    }

    public static void showIfUpdated(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        SharedPreferences prefs = activity.getSharedPreferences("seat_prefs", Context.MODE_PRIVATE);
        int seenRev = prefs.getInt(PREF_LAST_SEEN_VERSION, 0);
        if (seenRev < CURRENT_CHANGELOG_REV) {
            prefs.edit().putInt(PREF_LAST_SEEN_VERSION, CURRENT_CHANGELOG_REV).apply();
            showDialog(activity, true);
        }
    }

    public static void showDialog(Activity activity, boolean onlyLatestHighlight) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;

        ScrollView sv = new ScrollView(activity);
        sv.setPadding(36, 20, 36, 16);

        TextView tv = new TextView(activity);
        tv.setText(buildFormattedChangelog());
        tv.setTextSize(14f);
        tv.setLineSpacing(4f, 1.15f);
        tv.setTextColor(Color.parseColor("#E3E7F0"));
        sv.addView(tv);

        String title = onlyLatestHighlight
                ? "Обновлено до v" + BuildConfig.VERSION_NAME + " — что нового"
                : "История обновлений (установлена v" + BuildConfig.VERSION_NAME + ")";

        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton("Понятно", null)
                .show();
    }

    public static String buildFormattedChangelog() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ENTRIES.length; i++) {
            ReleaseEntry entry = ENTRIES[i];
            if (i > 0) sb.append("\n\n");
            sb.append(entry.version).append(" — ").append(entry.title).append("\n");
            for (String item : entry.items) {
                sb.append("\n• ").append(item);
            }
        }
        return sb.toString();
    }
}
