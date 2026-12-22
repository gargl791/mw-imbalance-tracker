package com.imbalancetracker;

import com.motivewave.platform.sdk.common.*;
import com.motivewave.platform.sdk.common.desc.*;
import com.motivewave.platform.sdk.draw.Figure;
import com.motivewave.platform.sdk.profile.VolumeProfile;
import com.motivewave.platform.sdk.profile.VolumeRow;
import com.motivewave.platform.sdk.study.Study;
import com.motivewave.platform.sdk.study.StudyHeader;

import java.awt.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@StudyHeader(
        namespace = "com.imbalancetracker",
        id = "IMBALANCE_TRACKER",
        rb = "com.imbalancetracker.nls.strings",
        name = "STUDY_NAME",
        menu = "MENU_VOLUME",
        menu2 = "MENU_ALPHA_VECTOR",
        desc = "STUDY_DESC",
        overlay = true,
        requiresVolume = true,
        requiresBarUpdates = true
)
public class ImbalanceTracker extends Study {

    private static final String TICKS_PER_ROW = "si.ticksPerRow";
    private static final String RATIO = "si.ratio";
    private static final String MIN_STACK = "si.minStack";
    private static final String MIN_VOLUME = "si.minVolume";
    private static final String MIN_VOLUME_ENABLED = "si.minVolumeEnabled";
    private static final String MIN_DELTA = "si.minDelta";
    private static final String MIN_DELTA_ENABLED = "si.minDeltaEnabled";
    private static final String MAX_LENGTH = "si.maxLength";
    private static final String MAX_LENGTH_ENABLED = "si.maxLengthEnabled";
    private static final String TILL_TOUCH = "si.tillTouch";
    private static final String BULL_COLOR = "si.bullColor";
    private static final String BEAR_COLOR = "si.bearColor";
    private static final String LINE_WIDTH = "si.lineWidth";
    private static final String DYNAMIC_HEIGHT = "si.dynamicHeight";
    private static final String IGNORE_ZERO = "si.ignoreZero";
    private static final String FUZZY_ENABLE = "si.fuzzyEnable";
    private static final String MAX_SEARCH_LEVEL = "si.maxSearchLevel";
    private static final String MAX_BARS = "si.maxBars";
    private static final String RTH = "si.rth";
    private static final String RESET_ON_SESSION = "si.resetOnSession";

    // RTH setting values
    private static final String VAL_RTH = "R";
    private static final String VAL_ETH = "E";
    private static final String VAL_CHART = "C";

    // Line alignment setting values
    private static final String VAL_ALIGN_START = "S";
    private static final String VAL_ALIGN_MIDDLE = "M";
    private static final String VAL_ALIGN_END = "E";

    // Setting keys for line alignment and offset
    private static final String LINE_ALIGN = "si.lineAlign";
    private static final String LINE_OFFSET = "si.lineOffset";

    /**
     * Cached settings to reduce repeated getSettings() calls during imbalance detection
     * and line extension. Initialized in precalculate() hook.
     */
    private static class CachedSettings {
        final int ticksPerRow;
        final double ratio;
        final int minStack;
        final double minVolume;
        final boolean minVolumeEnabled;
        final double minDelta;
        final boolean minDeltaEnabled;
        final int maxLength;
        final boolean maxLengthEnabled;
        final boolean tillTouch;
        final boolean ignoreZero;
        final boolean fuzzyEnable;
        final int maxSearchLevel;
        final int maxBars;
        final String rthSetting;  // RTH/ETH/Chart session setting
        final boolean resetOnSession;  // Reset calculation on new trading day

        // Display settings
        final Color bullColor;
        final Color bearColor;
        final int lineWidth;
        final boolean dynamicHeight;
        final String lineAlign;  // Line alignment (START/MIDDLE/END)
        final int lineOffset;    // Pixel offset for line positioning

        CachedSettings(Settings settings, Defaults defaults) {
            this.ticksPerRow = Math.max(1, settings.getInteger(TICKS_PER_ROW, 4));
            this.ratio = settings.getDouble(RATIO) / 100.0;
            this.minStack = settings.getInteger(MIN_STACK);
            this.minVolume = settings.getDouble(MIN_VOLUME);
            this.minVolumeEnabled = settings.getBoolean(MIN_VOLUME_ENABLED, false);
            this.minDelta = settings.getDouble(MIN_DELTA);
            this.minDeltaEnabled = settings.getBoolean(MIN_DELTA_ENABLED, false);
            this.maxLength = settings.getInteger(MAX_LENGTH);
            this.maxLengthEnabled = settings.getBoolean(MAX_LENGTH_ENABLED, false);
            this.tillTouch = settings.getBoolean(TILL_TOUCH);
            this.ignoreZero = settings.getBoolean(IGNORE_ZERO, false);
            this.fuzzyEnable = settings.getBoolean(FUZZY_ENABLE, false);
            this.maxSearchLevel = settings.getInteger(MAX_SEARCH_LEVEL);
            this.maxBars = settings.getInteger(MAX_BARS);
            this.rthSetting = settings.getString(RTH, VAL_CHART);
            this.resetOnSession = settings.getBoolean(RESET_ON_SESSION, true);

            // Display settings
            this.bullColor = settings.getColor(BULL_COLOR, defaults != null ? defaults.getBarUpColor() : Color.GREEN);
            this.bearColor = settings.getColor(BEAR_COLOR, defaults != null ? defaults.getBarDownColor() : Color.RED);
            this.lineWidth = settings.getInteger(LINE_WIDTH, 2);
            this.dynamicHeight = settings.getBoolean(DYNAMIC_HEIGHT, false);
            this.lineAlign = settings.getString(LINE_ALIGN, VAL_ALIGN_MIDDLE);
            this.lineOffset = settings.getInteger(LINE_OFFSET, 0);
        }
    }

    private transient CachedSettings cachedSettings;

    // ------------------------------------------------------------------------------------
    // Threading model
    //
    // Nothing in this study may block MotiveWave's tick-dispatch path (onTick / onBarOpen run
    // inside the chart's DataLoader.onTick). Anything that can wait on the tick store
    // (Instrument.forEachTick) runs on SLOW; cheap in-memory work runs on FAST. Both are single
    // thread, daemon, and time out when idle so nothing leaks if the study is removed.
    // ------------------------------------------------------------------------------------
    private static final ExecutorService FAST = newWorker("ImbalanceTracker-fast");
    private static final ExecutorService SLOW = newWorker("ImbalanceTracker-slow");

    private static ExecutorService newWorker(String name) {
        return new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
    }

    // Timing log (goes to MotiveWave's console output). Only slow / unusual events are logged.
    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final AtomicInteger MISMATCH_LOGS = new AtomicInteger();

    private static void log(String msg) {
        System.out.println(LocalTime.now().format(LOG_TIME) + " [ImbalanceTracker] " + msg);
    }

    private static void logSlow(String what, long startNanos, long thresholdMs) {
        long ms = (System.nanoTime() - startNanos) / 1_000_000L;
        if (ms >= thresholdMs) log(what + " took " + ms + " ms");
    }

    // While a line is still "alive" it is touched/ended by the developing bar. This is a cheap, throttled
    // check (no imbalance detection, no tick-store access). Set to false to only end lines when a bar closes.
    private static final boolean LIVE_TOUCH_ENABLED = true;
    private static final long LIVE_TOUCH_INTERVAL_NS = 250_000_000L;

    // Store completed imbalances by bar index (empty list = bar processed, no imbalances).
    private final ConcurrentNavigableMap<Integer, List<ImbalanceLine>> completedImbalances = new ConcurrentSkipListMap<>();
    // Track lines that are still candidates for extension
    private final Set<ImbalanceLine> activeLines = ConcurrentHashMap.newKeySet();

    // Live profile for the developing bar. All fields below are guarded by profileLock.
    private final Object profileLock = new Object();
    private transient VolumeProfile currentProfile;
    private volatile int currentBarIndex = -1;
    // true when the current profile has been fed every tick of its bar (study saw the bar open)
    private boolean currentProfileComplete = false;
    // true when the NEXT profile created will start from a bar open we observed
    private boolean nextProfileComplete = false;
    private double liveLow = Double.POSITIVE_INFINITY;
    private double liveHigh = Double.NEGATIVE_INFINITY;
    private long lastLiveTouchNanos = 0;

    private final Object extendLock = new Object();
    private final AtomicBoolean historyRunning = new AtomicBoolean(false);
    private final AtomicBoolean historyDirty = new AtomicBoolean(false);
    // Bumped whenever state is cleared / settings change so in-flight background work can discard its results.
    private volatile int stateEpoch = 0;

    // Session tracking for reset on new trading day
    private volatile long currentSessionStart = -1;

    @Override
    public void initialize(Defaults defaults) {
        var sd = createSD();
        var tab = sd.addTab(get("TAB_GENERAL"));

        var settings = tab.addGroup(get("LBL_SETTINGS"));

        // Session setting (RTH/ETH/Chart)
        var rthOptions = new ArrayList<NVP>();
        rthOptions.add(new NVP(get("LBL_RTH"), VAL_RTH));
        rthOptions.add(new NVP(get("LBL_ETH"), VAL_ETH));
        rthOptions.add(new NVP(get("LBL_CHART"), VAL_CHART));
        settings.addRow(new DiscreteDescriptor(RTH, get("LBL_SESSION"), VAL_CHART, rthOptions));
        settings.addRow(new BooleanDescriptor(RESET_ON_SESSION, get("LBL_RESET_ON_SESSION"), true));

        settings.addRow(new IntegerDescriptor(TICKS_PER_ROW, get("LBL_TICKS_PER_ROW"), 4, 1, 100, 1));
        settings.addRow(new DoubleDescriptor(RATIO, get("LBL_RATIO"), 300, 1, 10000, 10));
        settings.addRow(new IntegerDescriptor(MIN_STACK, get("LBL_MIN_STACK"), 3, 1, 20, 1));
        var fuzzy = new BooleanDescriptor(FUZZY_ENABLE, get("LBL_FUZZY_ENABLE"), false);
        var maxSearch = new IntegerDescriptor(MAX_SEARCH_LEVEL, get("LBL_MAX_SEARCH_LEVEL"), 5, 1, 50, 1);
        settings.addRow(fuzzy, maxSearch);

        var minVol = new DoubleDescriptor(MIN_VOLUME, get("LBL_MIN_VOLUME"), 10, 1, 1000000, 1);
        var minVolEnabled = new BooleanDescriptor(MIN_VOLUME_ENABLED, get("LBL_MIN_VOLUME_ENABLED"), false, false);
        settings.addRow(minVol, minVolEnabled);

        var minDelta = new DoubleDescriptor(MIN_DELTA, get("LBL_MIN_DELTA"), 100, 1, 1000000, 1);
        var minDeltaEnabled = new BooleanDescriptor(MIN_DELTA_ENABLED, get("LBL_MIN_DELTA_ENABLED"), false, false);
        settings.addRow(minDelta, minDeltaEnabled);

        var maxLength = new IntegerDescriptor(MAX_LENGTH, get("LBL_MAX_LENGTH"), 10, 1, 1000, 1);
        var maxLengthEnabled = new BooleanDescriptor(MAX_LENGTH_ENABLED, get("LBL_MAX_LENGTH_ENABLED"), false, false);
        settings.addRow(maxLength, maxLengthEnabled);
        settings.addRow(new IntegerDescriptor(MAX_BARS, get("LBL_MAX_BARS"), 100, 1, 10000, 1));
        settings.addRow(new BooleanDescriptor(TILL_TOUCH, get("LBL_TILL_TOUCH"), true));
        settings.addRow(new BooleanDescriptor(IGNORE_ZERO, get("LBL_IGNORE_ZERO"), false));

        var display = tab.addGroup(get("LBL_DISPLAY"));
        display.addRow(new ColorDescriptor(BULL_COLOR, get("LBL_BULL_COLOR"), defaults.getBarUpColor()));
        display.addRow(new ColorDescriptor(BEAR_COLOR, get("LBL_BEAR_COLOR"), defaults.getBarDownColor()));
        var lw = new IntegerDescriptor(LINE_WIDTH, get("LBL_LINE_WIDTH"), 2, 1, 10, 1);
        var dh = new BooleanDescriptor(DYNAMIC_HEIGHT, get("LBL_DYNAMIC_HEIGHT"), false);
        display.addRow(lw, dh);

        // Line alignment setting
        var alignOptions = new ArrayList<NVP>();
        alignOptions.add(new NVP(get("LBL_ALIGN_START"), VAL_ALIGN_START));
        alignOptions.add(new NVP(get("LBL_ALIGN_MIDDLE"), VAL_ALIGN_MIDDLE));
        alignOptions.add(new NVP(get("LBL_ALIGN_END"), VAL_ALIGN_END));
        display.addRow(new DiscreteDescriptor(LINE_ALIGN, get("LBL_LINE_ALIGN"), VAL_ALIGN_MIDDLE, alignOptions));
        display.addRow(new IntegerDescriptor(LINE_OFFSET, get("LBL_LINE_OFFSET"), 0, -100, 100, 1));

        sd.addDependency(new EnabledDependency(false, DYNAMIC_HEIGHT, LINE_WIDTH));
        sd.addDependency(new EnabledDependency(true, FUZZY_ENABLE, MAX_SEARCH_LEVEL));
        sd.addDependency(new EnabledDependency(true, MAX_LENGTH_ENABLED, MAX_LENGTH));
        sd.addDependency(new EnabledDependency(true, MIN_VOLUME_ENABLED, MIN_VOLUME));
        sd.addDependency(new EnabledDependency(true, MIN_DELTA_ENABLED, MIN_DELTA));

        var desc = createRD();
        desc.getPricePlot().setLabelPrefix(get("LBL_STACKED_IMBALANCE"));

        sd.addQuickSettings(RTH, TICKS_PER_ROW, RATIO, MIN_STACK, FUZZY_ENABLE, MAX_SEARCH_LEVEL, MIN_VOLUME, MIN_VOLUME_ENABLED, MIN_DELTA, MIN_DELTA_ENABLED, MAX_LENGTH, MAX_LENGTH_ENABLED, MAX_BARS, TILL_TOUCH);
        sd.rowAlign(FUZZY_ENABLE, MAX_SEARCH_LEVEL);
        sd.rowAlign(MIN_VOLUME, MIN_VOLUME_ENABLED);
        sd.rowAlign(MIN_DELTA, MIN_DELTA_ENABLED);
        sd.rowAlign(MAX_LENGTH, MAX_LENGTH_ENABLED);
    }

    /**
     * Pre-calculation hook for initialization before calculate() and calculateValues().
     * Used to cache settings for performance optimization.
     */
    @Override
    protected void precalculate(DataContext ctx) {
        // Lazy initialization: only build cache if it hasn't been built yet
        if (cachedSettings == null) {
            cachedSettings = new CachedSettings(getSettings(), ctx.getDefaults());
        }
    }

    @Override
    public void onSettingsUpdated(DataContext ctx) {
        super.onSettingsUpdated(ctx);
        // Rebuild cache immediately when settings change
        cachedSettings = new CachedSettings(getSettings(), ctx.getDefaults());
        // Row grouping/ratio/etc. change every result, so discard stale imbalances; history is recalculated.
        resetState();
    }

    /** Discards all calculated state. In-flight background work notices the epoch change and drops its results. */
    private void resetState() {
        stateEpoch++;
        currentSessionStart = -1;
        completedImbalances.clear();
        activeLines.clear();
        synchronized (profileLock) {
            currentProfile = null;
            currentBarIndex = -1;
            currentProfileComplete = false;
            nextProfileComplete = false;
            liveLow = Double.POSITIVE_INFINITY;
            liveHigh = Double.NEGATIVE_INFINITY;
        }
    }

    @Override
    protected void calculateValues(DataContext ctx) {
        var series = ctx.getDataSeries();
        if (series == null || series.size() == 0) return;

        requestHistory(ctx);
        super.calculateValues(ctx);
    }

    @Override
    public void onBarOpen(DataContext ctx) {
        // Runs inside the chart's tick dispatch: must stay cheap and must never touch the tick store.
        long t0 = System.nanoTime();
        checkSessionReset(ctx);
        var series = ctx.getDataSeries();
        if (series != null && series.size() > 0) {
            handleBarTransition(ctx, series.size() - 1);
        }
        super.onBarOpen(ctx);
        logSlow("onBarOpen on dispatch thread", t0, 20);
    }

    @Override
    protected void calculate(int index, DataContext ctx) {
        // Imbalances are only shown once a bar has closed, so there is no per-update work here.
        // Closed bars are handled in handleBarTransition()/finishBar(); history in calculateHistory().
    }

    /**
     * Checks if a new trading session has started and resets calculation state if enabled.
     * Uses the instrument's trading hours to determine session boundaries.
     */
    private void checkSessionReset(DataContext ctx) {
        if (cachedSettings == null || !cachedSettings.resetOnSession) return;

        var instr = ctx.getInstrument();
        var series = ctx.getDataSeries();
        boolean rth = resolveRTH(ctx);
        long now = ctx.getCurrentTime();
        // RTH: don't roll the session over until regular hours actually begin
        if (series == null || isExcluded(instr, now, rth)) return;

        long sessionStart = instr.getStartOfDay(now, rth);
        if (sessionStart == currentSessionStart) return;
        currentSessionStart = sessionStart;

        // Remove only the earlier sessions' bars. History skips them too, so nothing is rescanned.
        var it = completedImbalances.entrySet().iterator();
        while (it.hasNext()) {
            var e = it.next();
            int idx = e.getKey();
            if (idx < series.size() && series.getEndTime(idx) > sessionStart) break;
            e.getValue().forEach(activeLines::remove);
            it.remove();
        }
    }

    /** True when the session setting is RTH and this time falls outside regular hours. */
    private boolean isExcluded(Instrument instr, long time, boolean rth) {
        return rth && !instr.isInsideTradingHours(time, true);
    }

    private boolean isBarExcluded(DataSeries series, Instrument instr, int idx, boolean rth) {
        return isExcluded(instr, series.getStartTime(idx), rth)
                && isExcluded(instr, series.getEndTime(idx) - 1, rth);
    }

    // ------------------------------------------------------------------------------------
    // History (bars that closed before the study started / were backfilled)
    // ------------------------------------------------------------------------------------

    /** Requests a history pass. Requests that arrive while a pass is running are coalesced into one re-run. */
    private void requestHistory(DataContext ctx) {
        historyDirty.set(true);
        if (!historyRunning.compareAndSet(false, true)) return;
        SLOW.execute(() -> {
            try {
                while (historyDirty.getAndSet(false)) {
                    long t0 = System.nanoTime();
                    calculateHistory(ctx);
                    logSlow("history pass", t0, 100);
                }
            } catch (Throwable t) {
                log("history pass failed: " + t);
            } finally {
                historyRunning.set(false);
                if (historyDirty.get()) requestHistory(ctx);
            }
        });
    }

    private void calculateHistory(DataContext ctx) {
        if (cachedSettings == null) return;
        final int epoch = stateEpoch;
        var series = ctx.getDataSeries();
        int size = series.size();

        // Check if session changed and reset is enabled
        checkSessionReset(ctx);

        int maxBars = cachedSettings.maxBars;
        int minIdx = Math.max(0, size - maxBars);

        if (!completedImbalances.isEmpty() && completedImbalances.firstKey() < minIdx) {
            var old = completedImbalances.headMap(minIdx);
            for (List<ImbalanceLine> lines : old.values()) {
                lines.forEach(activeLines::remove);
            }
            old.clear();
        }

        // We only calculate up to lastCompletedBar. The developing bar is never shown.
        int lastCompletedBar = size - 2;
        List<Integer> barsToCalculate = new ArrayList<>();

        for (int i = minIdx; i <= lastCompletedBar; i++) {
            if (cachedSettings.resetOnSession && series.getEndTime(i) <= currentSessionStart) continue;
            if (isBarExcluded(series, ctx.getInstrument(), i, resolveRTH(ctx))) continue;
            if (!completedImbalances.containsKey(i)) {
                barsToCalculate.add(i);
            }
        }

        Map<Integer, List<ImbalanceLine>> newlyCalculated = new HashMap<>();
        if (!barsToCalculate.isEmpty()) {
            int start = -1;
            int end = -1;
            for (int idx : barsToCalculate) {
                if (start == -1) {
                    start = idx;
                    end = idx;
                } else if (idx == end + 1) {
                    end = idx;
                } else {
                    calculateProfilesInBulk(ctx, start, end, newlyCalculated);
                    start = idx;
                    end = idx;
                }
            }
            if (start != -1) {
                calculateProfilesInBulk(ctx, start, end, newlyCalculated);
            }
        }

        if (epoch != stateEpoch) return; // state was reset while we were scanning: results are stale

        for (var entry : newlyCalculated.entrySet()) {
            List<ImbalanceLine> lines = entry.getValue();
            // putIfAbsent: the live path may have finished the same bar while we were scanning
            if (completedImbalances.putIfAbsent(entry.getKey(), lines) == null) {
                activeLines.addAll(lines);
            }
        }

        extendLines(ctx);
        updateFigures();
        notifyRedraw();
    }

    // ------------------------------------------------------------------------------------
    // Live path: bar transitions
    // ------------------------------------------------------------------------------------

    /**
     * Called (from onBarOpen and from onTick, whichever sees the new bar first) when the index of the developing bar
     * changes. Hands the finished bar's already-built live profile to a background worker. This does NO tick-store
     * access and holds profileLock only long enough to swap a few fields.
     */
    private void handleBarTransition(DataContext ctx, int barIndex) {
        VolumeProfile finished = null;
        int finishedIdx = -1;
        boolean complete = false;

        synchronized (profileLock) {
            if (currentBarIndex == barIndex) return;
            if (currentBarIndex != -1 && currentBarIndex < barIndex) {
                finishedIdx = currentBarIndex;
                finished = currentProfile;
                complete = currentProfileComplete && finished != null;
                // we watched the previous bar roll over, so the next profile will see its bar from the open
                nextProfileComplete = true;
            } else {
                // first bar after load / clear, or the series moved backwards: we cannot vouch for completeness
                nextProfileComplete = false;
            }
            currentProfile = null;
            currentProfileComplete = false;
            currentBarIndex = barIndex;
            liveLow = Double.POSITIVE_INFINITY;
            liveHigh = Double.NEGATIVE_INFINITY;
        }

        if (finishedIdx != -1) {
            final int idx = finishedIdx;
            final VolumeProfile vp = finished;
            final boolean ok = complete;
            final int epoch = stateEpoch;
            FAST.execute(() -> finishBar(ctx, idx, vp, ok, epoch));
            if (barIndex - finishedIdx > 1) {
                // bars were skipped (e.g. data gap): let the history pass fill them in
                requestHistory(ctx);
            }
        }
    }

    /** Runs on FAST. Uses the live profile if it is provably complete, otherwise schedules a rebuild on SLOW. */
    private void finishBar(DataContext ctx, int idx, VolumeProfile vp, boolean complete, int epoch) {
        try {
            if (cachedSettings == null || epoch != stateEpoch) return;
            if (completedImbalances.containsKey(idx)) return;
            long t0 = System.nanoTime();

            var bars = ctx.getDataSeries();
            if (bars != null && idx < bars.size() && isBarExcluded(bars, ctx.getInstrument(), idx, resolveRTH(ctx))) return;

            String reject = null;
            if (!complete) {
                reject = "live profile incomplete (study started mid-bar)";
            } else {
                var series = ctx.getDataSeries();
                if (series == null || idx >= series.size()) {
                    reject = "bar index no longer valid";
                } else {
                    double profileVol = vp.getTotalVolume();
                    double barVol = series.getVolume(idx);
                    if (Math.abs(profileVol - barVol) > 0.5) {
                        reject = "volume mismatch live=" + profileVol + " bar=" + barVol;
                    }
                }
            }

            if (reject == null) {
                storeAndExtend(ctx, idx, detectImbalances(idx, vp), epoch);
                logSlow("finishBar(" + idx + ")", t0, 50);
            } else {
                int n = MISMATCH_LOGS.incrementAndGet();
                if (n <= 10 || n % 50 == 0) log("bar " + idx + ": " + reject + " -> rebuilding from tick store (#" + n + ")");
                SLOW.execute(() -> rebuildAndFinish(ctx, idx, epoch));
            }
        } catch (Throwable t) {
            log("finishBar(" + idx + ") failed: " + t);
        }
    }

    /** Runs on SLOW. Fallback: rebuild one bar from stored ticks (the only path that waits on the tick store). */
    private void rebuildAndFinish(DataContext ctx, int idx, int epoch) {
        try {
            if (cachedSettings == null || epoch != stateEpoch) return;
            if (completedImbalances.containsKey(idx)) return;
            var series = ctx.getDataSeries();
            if (series == null || idx < 0 || idx >= series.size()) return;

            long t0 = System.nanoTime();
            var instr = ctx.getInstrument();
            var barSize = series.getBarSize();
            boolean rth = resolveRTH(ctx);
            long start = Util.getStartOfBar(series.getStartTime(idx), series.getEndTime(idx), instr, barSize, rth);
            long end = Util.getEndOfBar(series.getStartTime(idx), series.getEndTime(idx), instr, barSize, rth);
            var profile = new VolumeProfile(start, end, instr, ticksPerRow());
            instr.forEachTick(start, end, rth, profile::onTick);
            logSlow("rebuild of bar " + idx + " from tick store", t0, 100);

            if (epoch != stateEpoch) return;
            storeAndExtend(ctx, idx, detectImbalances(idx, profile), epoch);
        } catch (Throwable t) {
            log("rebuildAndFinish(" + idx + ") failed: " + t);
        }
    }

    private void storeAndExtend(DataContext ctx, int idx, List<ImbalanceLine> lines, int epoch) {
        if (epoch != stateEpoch) return;
        // Empty lists are stored on purpose: "processed, nothing found" must not look like "not calculated yet".
        if (completedImbalances.putIfAbsent(idx, lines) == null) {
            activeLines.addAll(lines);
        }
        extendLines(ctx);
        updateFigures();
        notifyRedraw();
    }

    /**
     * Throttled check that ends lines touched by the developing bar. Only lines that are already extended up to the
     * previous closed bar are considered, so this can never skip a closed bar's own touch check.
     */
    private void applyLiveTouch(int liveIdx, double low, double high) {
        var cs = cachedSettings;
        if (cs == null || !cs.tillTouch) return;
        boolean changed = false;
        for (ImbalanceLine line : activeLines) {
            if (line.finished) continue;
            if (line.startBarIndex >= liveIdx) continue;
            if (line.endBarIndex < liveIdx - 1) continue;
            if (cs.maxLengthEnabled && liveIdx > line.startBarIndex + cs.maxLength) continue;
            if (line.price >= low && line.price <= high) {
                line.endBarIndex = liveIdx;
                line.finished = true;
                changed = true;
            }
        }
        if (changed) notifyRedraw();
    }

    private void updateFigures() {
        beginFigureUpdate();
        if (getFigures().isEmpty()) {
            addFigure(new ImbalanceFigure());
        }
        endFigureUpdate();
    }

    /**
     * Resolves the RTH boolean based on the user's session setting.
     * @param ctx the data context
     * @return true for RTH data, false for ETH data
     */
    private int ticksPerRow() {
        return cachedSettings != null ? cachedSettings.ticksPerRow : 4;
    }

    private boolean resolveRTH(DataContext ctx) {
        if (cachedSettings == null) return ctx.isRTH();
        return switch (cachedSettings.rthSetting) {
            case VAL_RTH -> true;
            case VAL_ETH -> false;
            default -> ctx.isRTH();  // VAL_CHART - follow chart setting
        };
    }

    private void calculateProfilesInBulk(DataContext ctx, int startIdx, int endIdx, Map<Integer, List<ImbalanceLine>> results) {
        var series = ctx.getDataSeries();
        if (startIdx > endIdx) return;

        long startTime = series.getStartTime(startIdx);
        long endTime = series.getEndTime(endIdx);

        long t0 = System.nanoTime();
        var calc = new BulkProfileCalculator(startIdx, endIdx, ctx, results);
        try {
            ctx.getInstrument().forEachTick(startTime, endTime, resolveRTH(ctx), calc);
            calc.finish();
            // The scan covered the whole time range, so any bar without ticks simply has no imbalances.
            for (int i = startIdx; i <= endIdx; i++) {
                results.putIfAbsent(i, Collections.emptyList());
            }
        } catch (Throwable t) {
            log("bulk profile scan failed for bars " + startIdx + "-" + endIdx + ": " + t);
        }
        logSlow("tick scan for bars " + startIdx + "-" + endIdx, t0, 100);
    }

    private class BulkProfileCalculator implements TickOperation {
        private int currentIdx;
        private final int endIdx;
        private final DataContext ctx;
        private VolumeProfile vp;
        private final DataSeries series;
        private final Map<Integer, List<ImbalanceLine>> results;

        BulkProfileCalculator(int startIdx, int endIdx, DataContext ctx, Map<Integer, List<ImbalanceLine>> results) {
            this.currentIdx = startIdx;
            this.endIdx = endIdx;
            this.ctx = ctx;
            this.series = ctx.getDataSeries();
            this.results = results;
            this.vp = createProfile(currentIdx);
        }

        @Override
        public void onTick(Tick tick) {
            if (currentIdx > endIdx) return;

            while (currentIdx <= endIdx && tick.getTime() >= series.getEndTime(currentIdx)) {
                finalizeCurrentBar();
                currentIdx++;
                if (currentIdx <= endIdx) {
                    vp = createProfile(currentIdx);
                }
            }

            if (vp != null && tick.getTime() >= series.getStartTime(currentIdx)) {
                vp.onTick(tick);
            }
        }

        private void finalizeCurrentBar() {
            if (vp != null) {
                List<ImbalanceLine> barImbalances = detectImbalances(currentIdx, vp);
                results.put(currentIdx, barImbalances);
                vp = null;
            }
        }

        void finish() {
            finalizeCurrentBar();
        }

        private VolumeProfile createProfile(int idx) {
            return new VolumeProfile(series.getStartTime(idx), series.getEndTime(idx), ctx.getInstrument(), ticksPerRow());
        }
    }

    private List<ImbalanceLine> detectImbalances(int barIndex, VolumeProfile vp) {
        List<VolumeRow> rows = vp.getRows();
        if (rows == null || rows.size() < 2) return Collections.emptyList();

        // Snapshot of the cached settings (may be cleared concurrently by clearState())
        CachedSettings cs = cachedSettings;
        if (cs == null) return Collections.emptyList();
        double ratio = cs.ratio;
        boolean minVolEnabled = cs.minVolumeEnabled;
        double minVol = minVolEnabled ? cs.minVolume : 0;
        boolean minDeltaEnabled = cs.minDeltaEnabled;
        double minDelta = minDeltaEnabled ? cs.minDelta : 0;
        boolean ignoreZero = cs.ignoreZero;
        int minStack = cs.minStack;
        boolean fuzzy = cs.fuzzyEnable;
        int maxSearch = cs.maxSearchLevel;

        boolean[] bull = new boolean[rows.size()];
        boolean[] bear = new boolean[rows.size()];

        for (int i = 0; i < rows.size() - 1; i++) {
            VolumeRow lowRow = rows.get(i);
            VolumeRow highRow = rows.get(i + 1);
            double bidLow = lowRow.getBidVolume();
            double askHigh = highRow.getAskVolume();

            // Bullish: Ask(High) vs Bid(Low)
            if (askHigh >= minVol && (!minDeltaEnabled || (askHigh - bidLow) >= minDelta)) {
                if ((bidLow > 0 && askHigh / bidLow >= ratio) || (bidLow <= 0 && !ignoreZero)) {
                    bull[i] = true;
                }
            }
            // Bearish: Bid(Low) vs Ask(High)
            if (bidLow >= minVol && (!minDeltaEnabled || (bidLow - askHigh) >= minDelta)) {
                if ((askHigh > 0 && bidLow / askHigh >= ratio) || (askHigh <= 0 && !ignoreZero)) {
                    bear[i] = true;
                }
            }
        }

        List<ImbalanceLine> result = new ArrayList<>();
        findStacks(barIndex, bull, rows, true, minStack, fuzzy, maxSearch, result);
        findStacks(barIndex, bear, rows, false, minStack, fuzzy, maxSearch, result);
        return result;
    }

    private void findStacks(int barIndex, boolean[] imbalances, List<VolumeRow> rows, boolean bullish, int minStack, boolean fuzzy, int maxSearch, List<ImbalanceLine> result) {
        if (fuzzy) {
            findFuzzyStacks(barIndex, imbalances, rows, bullish, minStack, maxSearch, result);
        } else {
            findContiguousStacks(barIndex, imbalances, rows, bullish, minStack, result);
        }
    }

    private void findFuzzyStacks(int barIndex, boolean[] imbalances, List<VolumeRow> rows, boolean bullish, int minStack, int maxSearch, List<ImbalanceLine> result) {
        boolean[] isStacked = new boolean[rows.size()];
        for (int i = 0; i <= rows.size() - maxSearch; i++) {
            int count = 0;
            for (int j = 0; j < maxSearch; j++) {
                if (i + j < imbalances.length && imbalances[i + j]) count++;
            }
            if (count >= minStack) {
                for (int j = 0; j < maxSearch; j++) {
                    if (i + j < imbalances.length && imbalances[i + j]) isStacked[i + j] = true;
                }
            }
        }

        for (int i = 0; i < rows.size(); i++) {
            if (isStacked[i]) {
                addLine(result, rows, i, barIndex, bullish);
            }
        }
    }

    private void findContiguousStacks(int barIndex, boolean[] imbalances, List<VolumeRow> rows, boolean bullish, int minStack, List<ImbalanceLine> result) {
        int count = 0;
        for (int i = 0; i < rows.size(); i++) {
            if (i < imbalances.length && imbalances[i]) {
                count++;
            } else {
                if (count >= minStack) {
                    for (int k = i - count; k < i; k++) {
                        // For contiguous:
                        // Bullish uses k+1 (Ask), Bearish uses k (Bid of pair k,k+1 ... actually check logic)
                        // Original logic:
                        // Bullish: index i is low row. Comparison was highRow(i+1) vs lowRow(i).
                        // If imbalance at i, it means Row i and Row i+1 have imbalance.
                        // Imbalance is usually drawn at the price of imbalance.
                        // Bullish: Ask > Bid. Ask is at i+1.
                        // Bearish: Bid > Ask. Bid is at i.
                        // Logic below matches original 'addLine' behavior approximately.
                        addLine(result, rows, k, barIndex, bullish);
                    }
                }
                count = 0;
            }
        }
        // Check trailing
        if (count >= minStack) {
            for (int k = rows.size() - count; k < rows.size(); k++) {
                addLine(result, rows, k, barIndex, bullish);
            }
        }
    }

    private void addLine(List<ImbalanceLine> result, List<VolumeRow> rows, int index, int barIndex, boolean bullish) {
        if (bullish) {
            if (index + 1 < rows.size())
                result.add(new ImbalanceLine(rows.get(index + 1).getStartPrice(), barIndex, true));
        } else {
            // Original: rows.get(actualK - 1) where actualK = k+1. So rows.get(k).
            // In original findContiguousStacks: k goes i-count to i.
            // actualK = k+1.
            // Bearish: rows.get(actualK - 1) -> rows.get(k).
            result.add(new ImbalanceLine(rows.get(index).getStartPrice(), barIndex, false));
        }
    }

    /** Start of the trading session containing the given bar, memoised per call (getStartOfDay is not free). */
    private long sessionOf(DataSeries series, Instrument instr, boolean rth, int barIndex, Map<Integer, Long> cache) {
        Long cached = cache.get(barIndex);
        if (cached != null) return cached;
        long value = instr.getStartOfDay(series.getStartTime(barIndex), rth);
        cache.put(barIndex, value);
        return value;
    }

    private void extendLines(DataContext ctx) {
        if (activeLines.isEmpty()) return;
        var cs = cachedSettings;
        if (cs == null) return;

        synchronized (extendLock) {
            var series = ctx.getDataSeries();
            int size = series.size();
            int maxLength = cs.maxLength;
            boolean maxLengthEnabled = cs.maxLengthEnabled;
            boolean tillTouch = cs.tillTouch;
            boolean resetOnSession = cs.resetOnSession;

            var instr = ctx.getInstrument();
            boolean rth = resolveRTH(ctx);
            Map<Integer, Long> sessionCache = new HashMap<>();

            // We iterate only active lines
            var it = activeLines.iterator();
            while (it.hasNext()) {
                ImbalanceLine line = it.next();
                if (line.finished) {
                    it.remove();
                    continue;
                }

                // "line.endBarIndex" is the last processed bar. We check from next one.
                int startCheck = Math.max(line.startBarIndex + 1, line.endBarIndex);

                // Limit the check range
                int effectiveMax = (maxLengthEnabled) ? (line.startBarIndex + maxLength) : (size - 1);
                int endCheck = Math.min(size - 1, effectiveMax);

                if (startCheck > endCheck) {
                    // Should not happen unless max length reached in past
                    if (maxLengthEnabled && line.endBarIndex >= line.startBarIndex + maxLength) {
                        line.finished = true;
                        it.remove();
                    }
                    continue;
                }

                if (resetOnSession && line.sessionStart == Long.MIN_VALUE) {
                    line.sessionStart = sessionOf(series, instr, rth, line.startBarIndex, sessionCache);
                }

                for (int j = startCheck; j <= endCheck; j++) {
                    // Session boundary check (line's own session is computed once and cached on the line)
                    if (resetOnSession && sessionOf(series, instr, rth, j, sessionCache) != line.sessionStart) {
                        line.finished = true;
                        break;
                    }
                    line.endBarIndex = j;
                    if (isBarExcluded(series, instr, j, rth)) continue;
                    // Price touch check (only when tillTouch enabled)
                    if (tillTouch && line.price >= series.getLow(j) && line.price <= series.getHigh(j)) {
                        line.finished = true;
                        break;
                    }
                }

                if (line.finished || (maxLengthEnabled && line.endBarIndex >= line.startBarIndex + maxLength)) {
                    line.finished = true;
                    it.remove();
                }
            }
        }
    }

    @Override
    public void onTick(DataContext ctx, Tick tick) {
        // Runs inside the chart's tick dispatch. Keep it to in-memory work under a very short lock.
        var series = ctx.getDataSeries();
        if (series == null) return;
        int barIndex = Math.max(0, series.size() - 1);

        if (barIndex != currentBarIndex) {
            handleBarTransition(ctx, barIndex);
        }

        // RTH setting: overnight ticks neither build profiles nor touch lines
        if (isExcluded(ctx.getInstrument(), tick.getTime(), resolveRTH(ctx))) return;

        boolean runTouch = false;
        double lo = 0, hi = 0;
        synchronized (profileLock) {
            if (currentBarIndex != barIndex) return; // lost a race with another transition; next tick will fix it
            if (currentProfile == null) {
                var instr = ctx.getInstrument();
                var barSize = series.getBarSize();
                boolean rth = resolveRTH(ctx);
                long start = Util.getStartOfBar(series.getStartTime(barIndex), series.getEndTime(barIndex), instr, barSize, rth);
                long end = Util.getEndOfBar(series.getStartTime(barIndex), series.getEndTime(barIndex), instr, barSize, rth);
                currentProfile = new VolumeProfile(start, end, instr, ticksPerRow());
                currentProfileComplete = nextProfileComplete;
                nextProfileComplete = false;
            }
            currentProfile.onTick(tick);

            double price = tick.getPrice();
            if (price < liveLow) liveLow = price;
            if (price > liveHigh) liveHigh = price;

            if (LIVE_TOUCH_ENABLED && !activeLines.isEmpty()) {
                long now = System.nanoTime();
                if (now - lastLiveTouchNanos >= LIVE_TOUCH_INTERVAL_NS) {
                    lastLiveTouchNanos = now;
                    runTouch = true;
                    lo = liveLow;
                    hi = liveHigh;
                }
            }
        }

        if (runTouch) {
            final int idx = barIndex;
            final double low = lo;
            final double high = hi;
            FAST.execute(() -> applyLiveTouch(idx, low, high));
        }
    }

    @Override
    public void clearState() {
        super.clearState();
        clearFigures();
        resetState();
        currentSessionStart = -1;
        lastLiveTouchNanos = 0;

        // Clear cached settings to force rebuild on next precalculate()
        cachedSettings = null;
    }

    private static class ImbalanceLine {
        final double price;
        final int startBarIndex;
        final boolean bullish;

        volatile int endBarIndex;
        volatile boolean finished = false;
        // Start of the session this line was created in (computed lazily, once)
        volatile long sessionStart = Long.MIN_VALUE;

        ImbalanceLine(double price, int startBarIndex, boolean bullish) {
            this.price = price;
            this.startBarIndex = startBarIndex;
            this.endBarIndex = startBarIndex;
            this.bullish = bullish;
        }
    }

    private class ImbalanceFigure extends Figure {
        /**
         * Pre-computed rendering data for a single imbalance line.
         * All coordinates and dimensions are calculated in layout() to minimize work in draw().
         */
        private static class LineRenderData {
            int xStart;
            int xEnd;
            int y;
            Color color;
            boolean dynamic;
            int yTop;      // For dynamic height mode
            int height;    // For dynamic height mode
        }

        // Cached rendering data for optimized draw performance
        private final List<LineRenderData> cachedLineData = new ArrayList<>();
        private Stroke cachedStroke;

        /**
         * Pre-compute all rendering data for visible imbalance lines.
         * This method MUST run on every call because pixel coordinates from ctx.translateTime()
         * and ctx.translateValue() are viewport-dependent (change with pan/zoom).
         * <p>
         * Performs:
         * - Settings caching (colors, width, dynamic mode, tickSize)
         * - Visible range calculation
         * - Lookback calculation for extended lines
         * - Time/price to pixel coordinate conversion
         * - Dynamic height calculations
         * <p>
         * All results are stored in cachedLineData for fast rendering in draw().
         */
        @Override
        public void layout(DrawContext ctx) {
            cachedLineData.clear();

            if (cachedSettings == null) return;

            var dataCtx = ctx.getDataContext();
            if (dataCtx == null) return;
            var series = dataCtx.getDataSeries();
            if (series == null || series.size() == 0) return;

            // Use cached settings
            Color bullColor = cachedSettings.bullColor;
            Color bearColor = cachedSettings.bearColor;
            boolean dynamic = cachedSettings.dynamicHeight;
            String lineAlign = cachedSettings.lineAlign;
            int lineOffset = cachedSettings.lineOffset;
            double tickSize = dataCtx.getInstrument().getTickSize() * cachedSettings.ticksPerRow; // row height
            cachedStroke = new BasicStroke(cachedSettings.lineWidth);

            // Determine visible range once
            long visibleStart = series.getVisibleStartTime();
            long visibleEnd = series.getVisibleEndTime();
            int startIdx = series.findIndex(visibleStart);
            int endIdx = series.findIndex(visibleEnd);
            if (startIdx < 0) startIdx = 0;
            if (endIdx < 0) endIdx = series.size() - 1;

            // Guard: ensure valid range for subMap
            if (startIdx > endIdx) return;

            // Calculate lookback once (use cached settings for performance)
            int lookback = 0;
            if (cachedSettings.maxLengthEnabled) {
                lookback = cachedSettings.maxLength;
            } else if (!completedImbalances.isEmpty()) {
                lookback = startIdx - completedImbalances.firstKey();
            }
            int effectiveStart = Math.max(0, startIdx - lookback);

            // Guard: ensure effectiveStart <= endIdx for valid subMap range
            if (effectiveStart > endIdx) return;

            // Pre-compute all line rendering data
            var subMap = completedImbalances.subMap(effectiveStart, true, endIdx, true);
            for (List<ImbalanceLine> lines : subMap.values()) {
                precomputeLines(ctx, series, lines, bullColor, bearColor, dynamic,
                               tickSize, visibleStart, visibleEnd, lineAlign, lineOffset);
            }

            // Update bounds (not critical for lines, but good practice)
            setBounds(null);
        }

        /**
         * Calculates the time position within a bar based on alignment setting.
         * Note: MotiveWave draws candles centered on startTime, so:
         * - Visual start of candle = startTime - barDuration/2
         * - Visual middle of candle = startTime
         * - Visual end of candle = startTime + barDuration/2
         */
        private long calculateAlignedTime(DataSeries series, int barIndex, String alignment) {
            long startTime = series.getStartTime(barIndex);
            if (Util.compare(alignment, VAL_ALIGN_MIDDLE)) {
                return startTime;
            }
            long endTime = series.getEndTime(barIndex);
            long halfDuration = (endTime - startTime) / 2;
            if (Util.compare(alignment, VAL_ALIGN_START)) {
                return startTime - halfDuration;
            }
            // VAL_ALIGN_END
            return startTime + halfDuration;
        }

        /**
         * Helper method to pre-compute rendering data for a list of imbalance lines.
         * Filters out non-visible lines and calculates all pixel coordinates.
         */
        private void precomputeLines(DrawContext ctx, DataSeries series,
                                    List<ImbalanceLine> lines, Color bullColor,
                                    Color bearColor, boolean dynamic, double tickSize,
                                    long visFirst, long visLast, String lineAlign, int lineOffset) {
            if (lines == null || lines.isEmpty()) return;

            for (ImbalanceLine line : lines) {
                // Safety check
                if (line.startBarIndex >= series.size() ||
                    line.endBarIndex >= series.size()) continue;

                long startTime = calculateAlignedTime(series, line.startBarIndex, lineAlign);
                long endTime = calculateAlignedTime(series, line.endBarIndex, lineAlign);

                // Visibility check
                if (startTime > visLast || endTime < visFirst) continue;

                // Pre-compute all coordinates with pixel offset
                LineRenderData data = new LineRenderData();
                data.xStart = ctx.translateTime(startTime) + lineOffset;
                data.xEnd = ctx.translateTime(endTime) + lineOffset;
                data.y = ctx.translateValue(line.price);
                data.color = line.bullish ? bullColor : bearColor;
                data.dynamic = dynamic;

                if (dynamic) {
                    int yTop = ctx.translateValue(line.price + tickSize);
                    data.yTop = yTop;
                    data.height = Math.abs(data.y - yTop);
                    if (data.height > 1) data.height -= 1;
                }

                cachedLineData.add(data);
            }
        }

        /**
         * Render all imbalance lines using pre-computed data from layout().
         * This method performs ONLY rendering operations - no calculations, no DataSeries access.
         * Expected execution time: 1-3ms (down from 15-40ms before optimization).
         * <p>
         * Operations:
         * - Set stroke (once, if not dynamic)
         * - Iterate cachedLineData
         * - Draw lines or rectangles using pre-computed coordinates
         */
        @Override
        public void draw(Graphics2D gc, DrawContext ctx) {
            if (cachedLineData.isEmpty()) return;

            // Set stroke once if not in dynamic mode (stroke cached in layout)
            boolean isDynamic = cachedLineData.get(0).dynamic;
            if (!isDynamic && cachedStroke != null) {
                gc.setStroke(cachedStroke);
            }

            // Only render - no calculations!
            for (LineRenderData data : cachedLineData) {
                gc.setColor(data.color);
                if (data.dynamic) {
                    gc.fillRect(data.xStart, data.y - (data.height / 2),
                               data.xEnd - data.xStart, data.height);
                } else {
                    gc.drawLine(data.xStart, data.y, data.xEnd, data.y);
                }
            }
        }
    }
}
