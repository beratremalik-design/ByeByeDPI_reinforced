package io.github.romanvht.byedpi.utility

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.TrafficStats
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * D4fix/4 (решение пользователя 2026-12-18): ПАССИВНЫЙ МОНИТОР ТРАФИКА —
 * замена авто-RTT-пробы баннера здоровья.
 *
 * МОТИВАЦИЯ. RTT-проба на старте движка попадала в фазу начальной
 * буферизации видео (bufferbloat): задержка в очередях закономерно
 * взлетает, через несколько секунд видео идёт нормально, а баннер
 * «большой пинг» уже поднят. Скорость под реальной нагрузкой — то,
 * что пользователь чувствует. RTT как индикатор здоровья удалён
 * ПОЛНОСТЬЮ (D4fix/5: и ручная проверка доменов тоже — меню «Проверить
 * здоровье сети» теперь показывает медиану скорости за 10 минут потока;
 * RTT-база после скана осталась только для автопилота).
 *
 * КАК РАБОТАЕТ (все параметры согласованы с пользователем):
 * - опрос 1 раз в секунду: дельта счётчиков ядра (/sys/class/net —
 *   ТОЛЬКО физические интерфейсы, туннель исключён, чтобы не считать
 *   байты дважды в VPN-режиме; fallback TrafficStats). НОЛЬ пакетов
 *   в сеть — монитор не может быть «маяком» для ТСПУ в принципе;
 * - ОДНА метрика для всего: скользящее среднее входящего за
 *   последние 10 с (rolling10) в КБ/с (1000 байт = 1 КБ). База,
 *   вердикты и сводка считаются по одной метрике — иначе «пила»
 *   буферизации видео (бурст на максимуме канала, затем пауза до
 *   отыгрыша буфера) даёт ложные срабатывания;
 * - ЭПИЗОД: поток начался (≥ 300 КБ суммарно за 10 с) → прогрев
 *   60 с (решение пользователя 2026-12-18: 20 → 60 с — на
 *   медленном канале наполнение буфера длится до минуты; во время
 *   прогрева наблюдаем, в базу/вердикты/счётчик не включаем, бурст
 *   логируем как потолок канала) → активный мониторинг. Тишина
 *   (rolling10 ниже активного порога) ≥ 120 с → эпизод закрыт;
 *   следующий поток открывает новый эпизод с новым прогревом —
 *   «ре-арм при следующем начале потока трафика» (решение
 *   пользователя 2026-12-18); за время тишины условия канала могли
 *   измениться, переобучение дёшево;
 * - DROP: rolling10 < 40% базы ≥ 15 с подряд → баннер «Скорость
 *   упала: было X, стало Y». База — медиана последних 60 активных
 *   секунд (активная секунда: rolling10 ≥ 20 КБ/с), зрелость ≥ 30;
 * - STALL: rolling10 < 50 КБ/с ≥ 10 с подряд при живом спросе до
 *   остановки (среднее за предыдущие 30 с ≥ 1 Мбит/с) → баннер
 *   «Трафик остановился» — нейтральная формулировка: пауза видео
 *   пассивно НЕОТЛИЧИМА от блокировки, решение за пользователем
 *   (решение пользователя 2026-12-18: «просто регистрировать
 *   остановку трафика»);
 * - антиспам: максимум 1 баннер-событие на эпизод; баннер живёт
 *   [EVENT_BANNER_MS] и исчезает сам;
 * - СВОДКА (решение пользователя 2026-12-18): счётчик КУМУЛЯТИВНЫЙ
 *   на весь запуск движка, паузы любой длины не мешают («7 минут
 *   смотрели, 3 минуты пауза — счётчик доберёт ещё 3 минуты»).
 *   Набралось 600 АКТИВНЫХ секунд (после прогрева) → медиана по
 *   всем активным секундам порции → ТИХОЕ уведомление в шторке
 *   (IMPORTANCE_LOW, без звука, в КБ/с); счётчик сбрасывается,
 *   копится следующая порция. При выключении движка — досрочная
 *   сводка, если в текущей порции ≥ 180 активных секунд;
 * - совет стратегии НЕ выдаётся — только данные (решение
 *   пользователя 2026-12-18);
 * - МЕНЮ «Проверить здоровье сети» (D4fix/5, решение пользователя
 *   2026-12-19): проверка доступности доменов удалена (пакеты в сеть,
 *   «не то, что чувствует пользователь»); пункт меню и тап по баннеру
 *   показывают ту же метрику, что и тихая сводка шторки: медиану
 *   входящей скорости за последние 600 АКТИВНЫХ секунд ([flowWindow] —
 *   окно живёт независимо от границ порций сводки) и текущую
 *   скорость rolling10; данных меньше минуты — подсказка;
 * - стоимость: 1 чтение счётчика в секунду — микросекунды CPU,
 *   радиомодуль не будится, батарея не чувствует.
 */
object TrafficMonitor {
    private const val TAG = "TrafficMonitor"

    /** Тик опроса счётчиков, мс. */
    private const val TICK_MS = 1_000L

    /** Старт эпизода: суммарный входящий за последние 10 с ≥ этого, байт. */
    private const val FLOW_START_BYTES = 300L * 1000

    /** Окно скользящего среднего, с. */
    private const val ROLLING_WINDOW_S = 10

    /** Прогрев эпизода, с. */
    private const val WARMUP_S = 60

    /** Активная секунда: rolling10 ≥ этого порога, КБ/с. */
    private const val ACTIVE_FLOOR_KBPS = 20

    /** Окно базы (активных секунд) и порог зрелости. */
    private const val BASELINE_WINDOW = 60
    private const val BASELINE_MATURE = 30

    /** DROP: доля базы и длительность устойчивого падения, с. */
    private const val DROP_FACTOR = 0.4
    private const val DROP_SUSTAIN_S = 15

    /** STALL: спрос до остановки (КБ/с ≡ 1 Мбит/с), пол, длительность, с. */
    private const val STALL_DEMAND_KBPS = 125
    private const val STALL_FLOOR_KBPS = 50
    private const val STALL_SUSTAIN_S = 10

    /** Конец эпизода: тишина (rolling10 ниже активного порога) ≥ этого, с. */
    private const val EPISODE_END_SILENCE_S = 120

    /** Сводка: активных секунд в порции (10 минут потока). */
    private const val BATCH_ACTIVE_S = 600

    /** Досрочная сводка при выключении движка: минимум активных секунд. */
    private const val BATCH_MIN_FINAL_S = 180

    /** D4fix/5: минимум активных секунд окна, чтобы показывать медиану
     * (меню «Проверить здоровье сети»): 1 минута потока. */
    const val FLOW_MEDIAN_MIN_S = 60

    /** Время жизни баннера-события, мс. */
    const val EVENT_BANNER_MS = 30_000L

    private const val CHANNEL_ID = "TrafficMonitor"
    private const val SUMMARY_NOTIFICATION_ID = 100

    /** D4fix/4: события баннера. */
    enum class Event { NONE, DROP, STALL }

    data class State(
        /** Движок запущен — монитор работает (в ожидании потока — бесплатно). */
        val monitoring: Boolean = false,
        /** Идёт эпизод потока. */
        val inEpisode: Boolean = false,
        /** Эпизод в прогреве (60 с). */
        val warmingUp: Boolean = false,
        /** Текущий rolling10, КБ/с (живая скорость). */
        val currentKbps: Int = 0,
        /** База (медиана активных секунд), КБ/с; 0 — не созрела. */
        val baselineKbps: Int = 0,
        /** Последнее событие (баннер показывается, пока свежо по [eventAt]). */
        val event: Event = Event.NONE,
        /** Параметры DROP: было/стало, КБ/с. */
        val eventWasKbps: Int = 0,
        val eventNowKbps: Int = 0,
        /** Момент последнего события (epoch ms); 0 — событий не было. */
        val eventAt: Long = 0,
        /** Прогресс порции сводки: активных секунд набрано (0..600). */
        val batchActiveSeconds: Int = 0,
        /** Сколько полных порций сводки выпущено за запуск движка. */
        val batchesDone: Int = 0,
        /** Медиана последней выпущенной порции, КБ/с (0 — сводок не было). */
        val lastSummaryKbps: Int = 0,
        /** D4fix/5: активных секунд потока в скользящем окне 10 минут (0..600). */
        val flowWindowSeconds: Int = 0,
        /** D4fix/5: медиана скорости за окно, КБ/с (0 — данных меньше минуты). */
        val flowMedianKbps: Int = 0,
    )

    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    // --- Рантайм тика (доступ только из job-корутины) ---
    private var app: Application? = null
    private var lastRx = -1L
    private val speeds = ArrayDeque<Long>()        // байт/с, до 40 с истории
    private var inEpisode = false
    private var warmingUp = false
    private var warmupLeft = 0
    private var ceilingKbps = 0                    // потолок канала (прогрев)
    private var silenceRun = 0
    private var dropRun = 0
    private var stallRun = 0
    private var episodeBannerFired = false
    private val baseWindow = ArrayDeque<Int>()     // последние 60 активных rolling10
    private val flowWindow = ArrayDeque<Int>()     // D4fix/5: последние 600 активных rolling10 (10 мин потока)
    private var batchSeconds = 0
    private val batchSamples = ArrayList<Int>()    // rolling10 активных секунд порции
    private var lastEvent = Event.NONE
    private var lastEventAt = 0L
    private var lastEventWas = 0
    private var lastEventNow = 0
    private var batchesDone = 0
    private var lastSummaryKbps = 0

    /**
     * Хук старта движка ([ServiceManager.startSession], включая
     * fallback-старт). Повторный вызов перезапускает монитор.
     */
    fun onEngineStarted(context: Application) {
        app = context.applicationContext as Application
        job?.cancel()
        resetRun()
        mutableState.value = State(monitoring = true)
        job = scope.launch { loop() }
        Log.i(TAG, "Traffic monitor started (passive, 1 Hz, zero packets)")
    }

    /**
     * Хук завершения движка ([ServiceManager.finish]). Штатный стоп
     * ([emitFinalSummary] = true) выпускает досрочную сводку порции,
     * если набрано ≥ [BATCH_MIN_FINAL_S] активных секунд.
     */
    fun onEngineStopped(context: Context, emitFinalSummary: Boolean) {
        job?.cancel()
        job = null
        val batch = batchSeconds
        try {
            if (emitFinalSummary && batch >= BATCH_MIN_FINAL_S && batchSamples.isNotEmpty()) {
                val median = medianOf(batchSamples)
                if (median > 0) showSummary(context, median, final = true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Final summary failed", e)
        } finally {
            resetRun()
            mutableState.value = State(lastSummaryKbps = lastSummaryKbps)
        }
        Log.i(TAG, "Traffic monitor stopped (batchSeconds=$batch, final=$emitFinalSummary)")
    }

    private fun resetRun() {
        lastRx = -1L
        speeds.clear()
        baseWindow.clear()
        flowWindow.clear()
        batchSamples.clear()
        inEpisode = false
        warmingUp = false
        warmupLeft = 0
        ceilingKbps = 0
        silenceRun = 0
        dropRun = 0
        stallRun = 0
        episodeBannerFired = false
        batchSeconds = 0
        lastEvent = Event.NONE
        lastEventAt = 0L
        lastEventWas = 0
        lastEventNow = 0
    }

    private suspend fun loop() {
        // Отмена — через CancellationException из delay() (job?.cancel());
        // tick() синхронный и точек отмены внутри не имеет.
        while (true) {
            delay(TICK_MS)
            try {
                tick()
            } catch (e: Exception) {
                Log.w(TAG, "Tick failed", e)
            }
        }
    }

    private fun tick() {
        val application = app ?: return
        val rx = readRxBytes()
        if (rx < 0) return
        val delta = if (lastRx < 0) 0L else (rx - lastRx).coerceAtLeast(0L)
        lastRx = rx
        speeds.addLast(delta)
        while (speeds.size > 40) speeds.removeFirst()

        val rollingBytes = rolling10()
        val curKbps = (rollingBytes / 1000L).toInt()

        // Старт эпизода: устойчивый поток (≥ 300 КБ суммарно за 10 с) —
        // отсекает фоновые синхронизации и пуш-уведомления.
        if (!inEpisode && speeds.size >= ROLLING_WINDOW_S &&
            sumLast(ROLLING_WINDOW_S) >= FLOW_START_BYTES
        ) {
            inEpisode = true
            warmingUp = true
            warmupLeft = WARMUP_S
            ceilingKbps = 0
            silenceRun = 0
            dropRun = 0
            stallRun = 0
            episodeBannerFired = false
            baseWindow.clear()
            Log.i(TAG, "Episode started (flow detected)")
        }

        var baselineKbps = 0
        var flowMedianKbps = 0

        if (inEpisode) {
            if (warmingUp) {
                // Прогрев: наблюдаем, в базу/вердикты/счётчик не включаем.
                // Бурст логируем как потолок канала (диагностика).
                ceilingKbps = maxOf(ceilingKbps, curKbps)
                warmupLeft--
                if (warmupLeft <= 0) {
                    warmingUp = false
                    Log.i(TAG, "Warm-up done, channel ceiling ~$ceilingKbps KB/s")
                }
            } else {
                val active = rollingBytes >= ACTIVE_FLOOR_KBPS * 1000L
                if (active) {
                    batchSeconds++
                    batchSamples.add(curKbps)
                    baseWindow.addLast(curKbps)
                    while (baseWindow.size > BASELINE_WINDOW) baseWindow.removeFirst()
                    // D4fix/5: окно «медиана за 10 активных минут» для меню
                    // «Проверить здоровье сети»; живёт независимо от границ
                    // порций сводки (порция сбрасывается — окно продолжает
                    // накапливать).
                    flowWindow.addLast(curKbps)
                    while (flowWindow.size > BATCH_ACTIVE_S) flowWindow.removeFirst()
                }
                val baseline = if (baseWindow.size >= BASELINE_MATURE) medianOf(baseWindow) else 0
                if (flowWindow.size >= FLOW_MEDIAN_MIN_S) flowMedianKbps = medianOf(flowWindow)

                // DROP: устойчивое падение относительно базы (та же метрика
                // rolling10 — «пила» буферизации не даёт ложных срабатываний).
                if (baseline > 0 && curKbps < (baseline * DROP_FACTOR).toInt()) {
                    dropRun++
                } else {
                    dropRun = 0
                }
                if (!episodeBannerFired && dropRun >= DROP_SUSTAIN_S) {
                    episodeBannerFired = true
                    lastEvent = Event.DROP
                    lastEventAt = System.currentTimeMillis()
                    lastEventWas = baseline
                    lastEventNow = curKbps
                    Log.i(TAG, "DROP event: baseline=$baseline KB/s, now=$curKbps KB/s")
                }

                // STALL: поток встал при живом спросе. Нейтрально — пауза
                // видео пассивно неотличима от блокировки.
                if (speeds.size >= ROLLING_WINDOW_S + 30) {
                    val prev30 = averageLast(30, offset = ROLLING_WINDOW_S)
                    if (prev30 >= STALL_DEMAND_KBPS * 1000L && rollingBytes < STALL_FLOOR_KBPS * 1000L) {
                        stallRun++
                    } else {
                        stallRun = 0
                    }
                    if (!episodeBannerFired && stallRun >= STALL_SUSTAIN_S) {
                        episodeBannerFired = true
                        lastEvent = Event.STALL
                        lastEventAt = System.currentTimeMillis()
                        Log.i(TAG, "STALL event (prev30=${prev30 / 1000} KB/s)")
                    }
                }

                // Сводка: порция набрала 600 активных секунд (кумулятивно,
                // паузы любой длины не мешают). Медиана порции → тихое
                // уведомление в шторке; счётчик сбрасывается.
                if (batchSeconds >= BATCH_ACTIVE_S && batchSamples.isNotEmpty()) {
                    val median = medianOf(batchSamples)
                    if (median > 0) showSummary(application, median, final = false)
                    batchSeconds = 0
                    batchSamples.clear()
                }
                baselineKbps = baseline
            }

            // Конец эпизода: тишина ≥ 120 с. Следующий поток открывает
            // новый эпизод с новым прогревом.
            if (rollingBytes < ACTIVE_FLOOR_KBPS * 1000L) silenceRun++ else silenceRun = 0
            if (silenceRun >= EPISODE_END_SILENCE_S) {
                inEpisode = false
                warmingUp = false
                Log.i(TAG, "Episode ended after silence (ceiling was ~$ceilingKbps KB/s)")
            }
        }

        mutableState.value = State(
            monitoring = true,
            inEpisode = inEpisode,
            warmingUp = warmingUp,
            currentKbps = curKbps,
            baselineKbps = baselineKbps,
            event = lastEvent,
            eventWasKbps = lastEventWas,
            eventNowKbps = lastEventNow,
            eventAt = lastEventAt,
            batchActiveSeconds = batchSeconds,
            batchesDone = batchesDone,
            lastSummaryKbps = lastSummaryKbps,
            flowWindowSeconds = flowWindow.size,
            flowMedianKbps = flowMedianKbps,
        )
    }

    // --- Измерение входящего трафика ---

    /**
     * Физические интерфейсы: Wi-Fi (wlan), мобильные (rmnet, ccmni),
     * проводные (eth, usb, rndis) — префиксы имён. Туннель (tun0) и
     * локальные интерфейсы НЕ считаются — в VPN-режиме трафик проходит
     * и через tun, и через физический интерфейс; берём физический
     * один раз, чтобы скорость была реальной, а не удвоенной.
     */
    private val PHYSICAL_PREFIXES =
        listOf("wlan", "rmnet", "ccmni", "eth", "usb", "rndis")

    /** Суммарный входящий по физическим интерфейсам; -1 — счётчики недоступны. */
    private fun readRxBytes(): Long {
        var sum = 0L
        var found = false
        try {
            val dir = File("/sys/class/net")
            val names = dir.list()
            if (names != null) {
                for (name in names) {
                    if (PHYSICAL_PREFIXES.none { name.startsWith(it) }) continue
                    val value = File(dir, "$name/statistics/rx_bytes")
                        .readText().trim().toLongOrNull() ?: continue
                    sum += value
                    found = true
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "rx_bytes read failed", e)
        }
        if (found) return sum
        // Fallback: суммарный счётчик ядра (может включать туннель —
        // скорость завышена ~2×, но вердикты относительные, это терпимо).
        val total = TrafficStats.getTotalRxBytes()
        return if (total >= 0) total else -1L
    }

    /** Скользящее среднее входящего за последние [ROLLING_WINDOW_S] с, байт/с. */
    private fun rolling10(): Long = averageLast(ROLLING_WINDOW_S, offset = 0)

    private fun sumLast(count: Int): Long {
        var sum = 0L
        var i = 0
        for (value in speeds) {
            if (i >= speeds.size - count) sum += value
            i++
        }
        return sum
    }

    /** Среднее за [count] с, окно заканчивается за [offset] с до текущей. */
    private fun averageLast(count: Int, offset: Int): Long {
        val list = speeds.toList()
        val end = list.size - offset
        val start = (end - count).coerceAtLeast(0)
        if (end <= start) return 0L
        var sum = 0L
        for (i in start until end) sum += list[i]
        return sum / (end - start)
    }

    private fun medianOf(values: Collection<Int>): Int {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    // --- Сводка в шторке уведомлений ---

    /**
     * Тихое уведомление-сводка (IMPORTANCE_LOW, setSilent — без звука,
     * без head-up: только строка в свёрнутых уведомлениях Android).
     */
    private fun showSummary(context: Context, medianKbps: Int, final: Boolean) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(NotificationManager::class.java)
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.traffic_channel),
                    NotificationManager.IMPORTANCE_LOW,
                )
                channel.enableLights(false)
                channel.enableVibration(false)
                channel.setShowBadge(false)
                manager?.createNotificationChannel(channel)
            }
            val textRes = if (final) R.string.traffic_summary_final else R.string.traffic_summary_text
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setSilent(true)
                .setContentTitle(context.getString(R.string.traffic_summary_title))
                .setContentText(context.getString(textRes, medianKbps))
                .setContentIntent(
                    PendingIntent.getActivity(
                        context, 0,
                        Intent(context, MainActivity::class.java),
                        PendingIntent.FLAG_IMMUTABLE,
                    )
                )
                .setAutoCancel(true)
                .build()
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                ?.notify(SUMMARY_NOTIFICATION_ID, notification)
            lastSummaryKbps = medianKbps
            batchesDone++
            Log.i(TAG, "Summary notification: median=$medianKbps KB/s (final=$final, batch #$batchesDone)")
        } catch (e: Exception) {
            Log.w(TAG, "Summary notification failed", e)
        }
    }
}
