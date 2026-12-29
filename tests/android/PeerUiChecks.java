package com.rideledger;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.List;

/** Runs the production screen in the separate test package, with a fictitious local trip. */
final class PeerUiChecks {
    static void run(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        if (!"com.rideledger.synctest".equals(context.getPackageName())) throw new AssertionError("UI test package is not isolated");
        context.getSharedPreferences("ui", 0).edit().remove("last_trip")
                .putBoolean(MainActivity.STARTUP_PERMISSIONS_REQUESTED, true).commit();
        Activity activity = instrumentation.startActivitySync(new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            instrumentation.runOnMainSync(() -> {
                View root = activity.getWindow().getDecorView();
                require(countText(root, "＋ 新建") == 1, "single creation entry missing");
                require(text(root, "暂无旅行") != null && description(root, "切换主题") != null &&
                        text(root, "删除旅行") == null, "empty trips and appearance controls");
                require(text(root, "新建旅行") == null && text(root, "加入小队") != null, "team join entry was missing");
            });
            require(transport(activity).nearby == null, "empty screen started a sync coordinator");
            JobInfo job = context.getSystemService(JobScheduler.class).getPendingJob(SyncBackground.PERIODIC);
            require(job != null && job.isPeriodic() && job.isPersisted() &&
                    job.getIntervalMillis() == 15 * 60 * 1000L && job.getRequiredNetwork() == null,
                    "background fallback was not scheduled as a persisted near-field job");
        } finally { instrumentation.runOnMainSync(activity::finish); instrumentation.waitForIdleSync(); }
    }

    private static int countText(View view, String expected) {
        int count = view instanceof TextView && expected.contentEquals(((TextView) view).getText()) ? 1 : 0;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) count += countText(group.getChildAt(i), expected);
        }
        return count;
    }

    static void runTeam(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        require("com.rideledger.synctest".equals(context.getPackageName()), "UI test package is not isolated");
        PeerProtocolChecks.Ctx other = new PeerProtocolChecks.Ctx(context);
        try (LedgerStore store = new LedgerStore(context); LedgerStore companion = new LedgerStore(other)) {
            LedgerStore.Trip trip = store.createTeam("小队界面检查", Arrays.asList("骑手甲", "骑手乙"));
            LedgerStore.Trip peer = companion.joinTrip(store.inviteCode(trip), "m2");
            context.getSharedPreferences("ui", 0).edit().putString("last_trip", trip.id)
                    .putBoolean(MainActivity.STARTUP_PERMISSIONS_REQUESTED, true).commit();
            Activity activity = instrumentation.startActivitySync(new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                PeerSync sync = transport(activity).nearby;
                require(sync != null, "group coordinator not running on open");
                LedgerStyle style = new LedgerStyle(context);
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> text(activity.getWindow().getDecorView(), "复盘").performClick());
                waitForText(instrumentation, activity, "暂无记录");
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    TextView noRecords = text(root, "暂无记录");
                    TextView noSpending = text(reviewSection(root, "总支出"), "暂无支出");
                    require(text(root, "本机已保存\n尚未核对") != null, "offline review misrepresented its peer state");
                    require(noRecords != null && noSpending != null && noRecords.getTextSize() == noSpending.getTextSize()
                            && noRecords.getCurrentTextColor() == style.title && noSpending.getCurrentTextColor() == style.muted
                            && text(root, "0 笔") != null && !containsText(root, "待结算"),
                            "empty ledger headline, spending, or settlement status is inconsistent");
                    require(text(root, "新增支出").performClick(), "empty ledger did not open quick entry");
                });
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    require(text(root, "快速记账") == null && amount(root) != null && paymentControl(root) != null, "group quick entry missing");
                    View save = text(root, "保存");
                    View cash = text(root, "现金管理");
                    require(fullyVisible(labeledInput(root, "支付金额")) && fullyVisible(labeledInput(root, "货币")) &&
                            fullyVisible(labeledInput(root, "备注（可选）")) && fullyVisible(save) &&
                            containingScroll(save).getScrollY() == 0, "quick entry requires scrolling on the first screen");
                    require(containingScroll(save) == containingScroll(cash) && text(root, "入账") != null
                            && text(root, "还款") != null && text(root, "换汇") != null,
                            "cash actions are missing from the quick-entry page");
                    requireNext(labeledInput(root, "支付金额"), labeledInput(root, "货币"));
                    DisplayChecks.inputAlignment(root, labeledInput(root, "支付金额"));
                    ViewGroup titleRow = (ViewGroup) text(root, trip.name).getParent();
                    require(titleRow.getChildCount() == 1 && titleRow.getPaddingTop() >= style.dp(16),
                            "entry heading is crowded or still has a sync control");
                    requireNext(labeledInput(root, "货币"), labeledInput(root, "备注（可选）"));
                    amount(root).setText("1.01");
                    require(save.performClick(), "group save action missing");
                    save.performClick();
                    require(text(activity.getWindow().getDecorView(), "复盘").performClick(), "review navigation missing");
                });
                waitForRecordStatus(instrumentation, activity, "1.01 CNY", true);
                require(store.events(trip.id).size() == 1 && store.summary(trip.id).spent.get("CNY") == 101L,
                        "group could not record offline");
                awaitBadge(instrumentation, activity, "无连接。点击重新连接", 3000);
                teamExchange(sync, companion, peer, other);
                try {
                    waitForRecordStatus(instrumentation, activity, "1.01 CNY", false);
                } catch (AssertionError error) {
                    throw new AssertionError(error.getMessage() + ", engine=" + sync.syncState().confirmedThrough
                            + ", disk=" + SyncEngine.confirmedThrough(context, store, store.getTrip(trip.id))
                            + ", roster=" + store.teamSeatCount(trip.id)
                            + ", received=" + companion.events(peer.id).size()
                            + ", checkpoint entries=" + context.getSharedPreferences("peer_checkpoints", 0).getAll().size());
                }
                instrumentation.runOnMainSync(() -> {
                    text(activity.getWindow().getDecorView(), "记账").performClick();
                    amount(activity.getWindow().getDecorView()).setText("7.77");
                });
                long older = store.events(trip.id).get(0).at - 60000;
                LedgerStore.Event late = new LedgerStore.Event(java.util.UUID.randomUUID().toString(), peer.id,
                        "expense", older, new JSONObject().put("payer", peer.localPerson).put("currency", "USD")
                        .put("amount", 500).put("mode", "shared").put("shares", peer.team.shares(500, peer.localPerson, false)));
                companion.mergeStrict(peer.id, new JSONArray().put(late.json()));
                teamExchange(sync, companion, peer, other);
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    require("7.77".contentEquals(amount(root).getText()), "incoming record cleared quick entry draft");
                    require(text(root, "复盘").performClick(), "review navigation missing");
                });
                waitForText(instrumentation, activity, "2 笔");
                LedgerStore.Summary originalCash = store.summary(trip.id);
                require(originalCash.teamCash.get("m1").get("CNY") == -101L &&
                                originalCash.teamCash.get("m2").get("USD") == -500L,
                        "review changed the original signed ledger amounts");
                waitForText(instrumentation, activity, "2 笔", review -> {
                    require(text(review, "2 笔") != null, "synced record was not visible");
                    require(containsText(review, "上次核对") && text(review, "已同步") == null,
                            "review is missing the previous check time or still shows an unconditional sync claim");
                    View newer = recordContaining(review, "1.01 CNY");
                    View backdated = recordContaining(review, "5.00 USD");
                    require(newer != null && backdated != null && newer.getParent() == backdated.getParent() &&
                            ((ViewGroup) newer.getParent()).indexOfChild(newer) < ((ViewGroup) backdated.getParent()).indexOfChild(backdated),
                            "an older record arriving during sync changed the chronological order");
                    java.util.Set<android.view.ViewParent> sections = new java.util.HashSet<>();
                    for (String title : new String[]{"总支出", "现金余额", "旅行记录"}) {
                        ViewGroup card = reviewSection(review, title);
                        require(sections.add(card), "review sections are not visually separated");
                        if ("总支出".equals(title)) {
                            require(containsText(card, "折合") && description(card, "CNY 分类分布，合计 1.01 CNY") != null,
                                    "review confused original and converted spending");
                            CurrencyPager pager = (CurrencyPager) description(card, "支出统计币种");
                            require(pager != null && "CNY".equals(pager.selectedCode())
                                            && text(card, "CNY") == null && !containsText(card, "分类分布"),
                                    "spending chart added a redundant selector or caption");
                            pager.selectCode("USD");
                            require(description(card, "USD 分类分布，合计 5.00 USD") != null
                                            && description(card, "未分类 100%，5.00 USD") != null,
                                    "currency switch did not replace both the donut and legend");
                            pager.selectCode("CNY");
                            require(description(card, "未分类 100%，1.01 CNY") != null,
                                    "switching back kept a foreign currency in the chart");
                        }
                        if ("现金余额".equals(title)) {
                            checkCashBalanceGroups(card, "USD", "-5.00", "0.00", "-5.00", "0.00");
                            checkCashBalanceGroups(card, "CNY", "-1.01", "-1.01", "0.00", "0.00");
                        }
                    }
                    for (String filter : new String[]{"全部", "支出", "入账", "换汇"}) {
                        TextView chip = text(review, filter);
                        require(chip != null && ((android.widget.LinearLayout.LayoutParams) chip.getLayoutParams()).weight == 1 &&
                                chip.getParent().getParent() instanceof android.widget.HorizontalScrollView,
                                "filters must share a horizontal scroll track");
                    }
                    checkCashCurrencyStrip(activity);
                });
                companion.add(peer.id, "opening", new JSONObject().put("person", peer.localPerson)
                        .put("currency", "USD").put("amount", 1000));
                companion.add(peer.id, "topup", new JSONObject().put("person", peer.localPerson)
                        .put("currency", "USD").put("amount", 250));
                teamExchange(sync, companion, peer, other);
                waitForText(instrumentation, activity, "4 笔");
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    require(text(root, "现金管理") == null && text(root, "还款") == null &&
                            countText(root, "换汇") == 1 && description(root, "换汇") == null,
                            "cash actions still appeared in review");
                    checkCashBalanceGroups(reviewSection(root, "现金余额"), "USD", "7.50", "0.00", "7.50", "12.50");
                    View history = reviewSection(root, "旅行记录");
                    require(text(history, "入账").performClick(), "cash history filter was missing");
                    require(text(history, "2 / 4 笔") != null && recordContaining(history, "现金入账 +10.00 USD") != null &&
                            recordContaining(history, "现金入账 +2.50 USD") != null,
                            "opening and top-up were not both included in cash history");
                    text(history, "全部").performClick();
                });
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    checkCurrencyForms(instrumentation, activity, store, trip);
                    instrumentation.runOnMainSync(() -> text(activity.getWindow().getDecorView(), "复盘").performClick());
                }
                waitForText(instrumentation, activity, "5 笔");
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    require(recordContaining(root, "现金入账 +2.50 CNY") != null,
                            "cash recorded from quick entry did not appear in review");
                });
                checkRecordExpansion(instrumentation, activity, store, trip, sync, companion, peer, other);
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    require(text(root, "旅行").performClick(), "travel navigation missing");
                    root = activity.getWindow().getDecorView();
                    require(countText(root, "＋ 新建") == 1 && text(root, "邀请同伴") != null, "first setup entries missing");
                    require(text(root, "蓝牙连接") == null && text(root, "热点地址直连") == null &&
                            text(root, "重新连接并补传") == null, "manual sync controls appeared in group trip");
                    text(root, "复盘").performClick();
                    text(activity.getWindow().getDecorView(), "旅行").performClick();
                });
                waitForText(instrumentation, activity, "＋ 新建");
                instrumentation.runOnMainSync(() -> require(text(activity.getWindow().getDecorView(), "总支出") == null,
                        "a stale review load replaced the trips page"));
            } finally { instrumentation.runOnMainSync(activity::finish); instrumentation.waitForIdleSync(); }
        } finally { other.cleanup(); }
    }

    static void runFirstSyncCardColors(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        PeerProtocolChecks.Ctx other = new PeerProtocolChecks.Ctx(context);
        try (LedgerStore store = new LedgerStore(context); LedgerStore companion = new LedgerStore(other)) {
            LedgerStore.Trip trip = store.createOpenTeam("卡片确认检查", "甲", 2);
            LedgerStore.Trip pending = companion.joinTrip(store.inviteCode(trip), "乙");
            Team.Identity identity = Team.Identity.load(other);
            JSONObject grant = store.enroll(trip, Team.Identity.load(context), identity.deviceId, identity.key, "", "乙");
            companion.acceptSeat(pending, grant, identity.deviceId, identity.key, grant.getString("member"));
            LedgerStore.Trip peer = companion.getTrip(trip.id);
            LedgerActions localActions = new LedgerActions(store), peerActions = new LedgerActions(companion);
            localActions.expense(trip, trip.localPerson, "CNY", "11.23", false, "首轮本机");
            peerActions.expense(peer, peer.localPerson, "USD", "24.56", false, "首轮同伴");
            context.getSharedPreferences("ui", 0).edit().putString("last_trip", trip.id)
                    .putBoolean(MainActivity.STARTUP_PERMISSIONS_REQUESTED, true).commit();
            Activity activity = instrumentation.startActivitySync(new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                LedgerStyle style = new LedgerStyle(context);
                PeerSync sync = transport(activity).nearby;
                require(sync != null, "group coordinator not running on open");
                instrumentation.runOnMainSync(() -> text(activity.getWindow().getDecorView(), "复盘").performClick());
                waitForRecordStatus(instrumentation, activity, "11.23 CNY", true);
                instrumentation.runOnMainSync(() -> require(text(activity.getWindow().getDecorView(), "查看全部").performClick(),
                        "full records could not open before sync"));
                waitForText(instrumentation, activity, "全部记录");
                waitForRecordStatus(instrumentation, activity, "11.23 CNY", true);

                // One real session with records in both directions while the full list is open.
                teamExchange(sync, companion, peer, other);
                waitForRecordStatus(instrumentation, activity, "11.23 CNY", false);
                waitForRecordStatus(instrumentation, activity, "24.56 USD", false);
                require(store.events(trip.id).size() == 2 && companion.events(peer.id).size() == 2,
                        "the first exchange did not produce exactly two records on each device");
                instrumentation.runOnMainSync(() -> require(description(activity.getWindow().getDecorView(), "返回").performClick(),
                        "the open record list was replaced during sync"));
                waitForRecordStatus(instrumentation, activity, "24.56 USD", false);

                // Insert after the next session freezes both journals, before it receives a new peer row.
                peerActions.expense(peer, peer.localPerson, "USD", "31.57", false, "下一笔同伴");
                teamExchange(sync, companion, peer, other, PeerRoutePolicy.Channel.WIFI, () -> {
                    try { localActions.expense(trip, trip.localPerson, "CNY", "43.89", false, "会话中的本机新账"); }
                    catch (Exception error) { throw new AssertionError(error); }
                });
                waitForText(instrumentation, activity, "4 笔");
                waitForRecordStatus(instrumentation, activity, "43.89 CNY", true);
                require(companion.events(peer.id).size() == 3,
                        "a simultaneous local entry unexpectedly entered the frozen outbound journal");
                require(SyncEngine.confirmedThrough(context, store, trip) < store.snapshot(trip.id).syncPoint.row,
                        "advancing an inbound checkpoint skipped pending local work");
            } finally { instrumentation.runOnMainSync(activity::finish); instrumentation.waitForIdleSync(); }
        } finally { other.cleanup(); }
    }

    static void runQuickDrafts(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        try (LedgerStore store = new LedgerStore(context)) {
            LedgerStore.Trip first = store.createTeam("草稿甲旅行", Arrays.asList("甲"));
            LedgerStore.Trip second = store.createTeam("草稿乙旅行", Arrays.asList("乙"));
            context.getSharedPreferences("ui", 0).edit().putString("last_trip", first.id)
                    .putBoolean(MainActivity.STARTUP_PERMISSIONS_REQUESTED, true).commit();
            Activity activity = instrumentation.startActivitySync(new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                String firstTrip = first.name, secondTrip = second.name;
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    requireQuickTripTitle(root, firstTrip);
                    amount(root).setText("31.");
                    labeledInput(root, "备注（可选）").setText("甲的草稿");
                    labeledInput(root, "货币").setText("U");
                    clickDraftPages(activity, "复盘", "记账", "旅行", "记账");
                    requireDraft(activity, "31.", "甲的草稿");
                    require("U".contentEquals(labeledInput(activity.getWindow().getDecorView(), "货币").getText()), "partial currency was lost");
                    clickDraftPages(activity, "旅行");
                    root = activity.getWindow().getDecorView();
                    View firstCard = text(root, firstTrip);
                    ScrollView trips = firstCard == null ? null : containingScroll(firstCard);
                    require(trips != null && text(trips, secondTrip) != null &&
                            text(root, "导入备份") != null && text(trips, "导入备份") == null &&
                            text(root, "旅行") != null && text(trips, "旅行") == null,
                            "trip cards must scroll independently of tools and navigation");
                    View backup = text(root, "备份与管理");
                    View peers = text(root, "同行与同步");
                    require(backup != null && peers != null && backup.getParent() != peers.getParent()
                            && backup.getParent().getParent() instanceof TripToolbar,
                            "the two tool groups need distinct labeled cards");
                    TripToolbar tools = (TripToolbar) backup.getParent().getParent();
                    require(tools.getOrientation() == android.widget.LinearLayout.VERTICAL
                            && tools.getChildAt(0) == backup.getParent() && tools.getChildAt(1) == peers.getParent(),
                            "trip tools should always stack storage above sharing");
                    clickDraftPages(activity, secondTrip);
                    requireDraft(activity, "", "");

                    root = activity.getWindow().getDecorView();
                    requireQuickTripTitle(root, secondTrip);
                    amount(root).setText("0");
                    labeledInput(root, "备注（可选）").setText("乙的草稿");
                    clickDraftPages(activity, "保存", "复盘", "记账");
                    requireDraft(activity, "0", "乙的草稿");
                    require(!text(activity.getWindow().getDecorView(), "保存").isEnabled(), "a returning form allowed a second in-flight save");
                });
                waitForQuickSaveButton(instrumentation, activity);
                require(store.events(first.id).isEmpty() && store.events(second.id).isEmpty(), "draft or failed save became a ledger entry");
                instrumentation.runOnMainSync(() -> {
                    requireDraft(activity, "0", "乙的草稿");
                    amount(activity.getWindow().getDecorView()).setText("22.00");
                    clickDraftPages(activity, "保存", "旅行", firstTrip);
                    requireDraft(activity, "31.", "甲的草稿");
                    clickDraftPages(activity, "旅行", secondTrip);
                    require(!text(activity.getWindow().getDecorView(), "保存").isEnabled(), "saving form was reopened as a second entry");
                });
                waitForQuickSaveButton(instrumentation, activity);
                instrumentation.runOnMainSync(() -> {
                    requireDraft(activity, "", "");
                    clickDraftPages(activity, "旅行", firstTrip);
                    requireDraft(activity, "31.", "甲的草稿");
                });
                require(store.events(first.id).isEmpty() && store.events(second.id).size() == 1, "submission did not clear just the saved trip");
            } finally {
                instrumentation.runOnMainSync(activity::finish);
                instrumentation.waitForIdleSync();
            }
        }
    }

    private static void requireQuickTripTitle(View root, String tripName) {
        TextView title = text(root, tripName);
        require(title != null && !title.isClickable() && !title.hasOnClickListeners() &&
                description(root, "切换旅行，" + tripName) == null, "expected a static quick-entry title for " + tripName);
    }

    private static void clickDraftPages(Activity activity, String... labels) {
        for (String label : labels) {
            View button = text(activity.getWindow().getDecorView(), label);
            while (button != null && !button.isClickable() && button.getParent() instanceof View)
                button = (View) button.getParent();
            require(button != null && button.performClick(), "missing form action " + label);
        }
    }

    private static void requireDraft(Activity activity, String amountText, String noteText) {
        View root = activity.getWindow().getDecorView();
        require(amountText.contentEquals(amount(root).getText()) &&
                noteText.contentEquals(labeledInput(root, "备注（可选）").getText()), "unexpected amount or note after restoring draft");
    }

    private static void waitForQuickSaveButton(Instrumentation instrumentation, Activity activity) {
        java.util.concurrent.atomic.AtomicBoolean enabled = new java.util.concurrent.atomic.AtomicBoolean();
        long deadline = SystemClock.elapsedRealtime() + 5000;
        do {
            instrumentation.runOnMainSync(() -> enabled.set(text(activity.getWindow().getDecorView(), "保存").isEnabled()));
            if (enabled.get()) return;
            SystemClock.sleep(40);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("the quick-entry submission did not finish");
    }

    static void runCustomSplit(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        try (LedgerStore store = new LedgerStore(context)) {
            LedgerStore.Trip trip = store.createTeam("分摊界面检查", Arrays.asList("甲", "乙"));
            context.getSharedPreferences("ui", 0).edit().putString("last_trip", trip.id)
                    .putBoolean(MainActivity.STARTUP_PERMISSIONS_REQUESTED, true).commit();
            Activity activity = instrumentation.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    require(description(root, "付款人，甲（我），点按切换") == paymentControl(root) &&
                            text(root, "多人付款") == null && paymentControl(root).performClick(), "payer menu did not open");
                });
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> {
                    View popup = windowWithText("多人付款");
                    require(popup != null && text(popup, "甲（我）") != null && text(popup, "乙") != null,
                            "payer menu did not offer both members and multiple payment");
                    require(activity.findViewById(android.R.id.content).getTag(R.id.ledger_blur_layer) != null,
                            "missing backdrop behind a payer menu");
                    choosePopupRow("乙");
                    View root = activity.getWindow().getDecorView();
                    View equal = description(root, "分摊方式，全员平摊");
                    View personal = description(root, "分摊方式，仅付款人");
                    View custom = description(root, "分摊方式，手动分摊");
                    require(fullyVisible(equal) && fullyVisible(personal) && fullyVisible(custom) && equal.isSelected()
                            && !personal.isSelected() && !custom.isSelected(), "direct split choices are missing or inconsistent");
                    require(personal.performClick() && personal.isSelected() && !equal.isSelected(),
                            "personal split did not switch directly");
                    require(custom.performClick(), "custom split fields did not open");
                });
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> {
                    View dialog = windowWithText("手动分摊");
                    require(dialog != null && description(dialog, "分摊金额，甲（我）") instanceof EditText &&
                            description(dialog, "分摊金额，乙") instanceof EditText && text(dialog, "付款人") == null,
                            "custom sheet omitted shares or repeated the payer");
                    ((EditText) description(dialog, "分摊金额，乙")).setText("7");
                    text(dialog, "取消").performClick();
                });
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    require(description(root, "付款人，乙，点按切换") != null &&
                            description(root, "分摊方式，仅付款人").isSelected() && amount(root).isEnabled()
                            && amount(root).length() == 0, "cancelling a custom split changed the payer, rule or amount");
                    description(root, "分摊方式，手动分摊").performClick();
                });
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> {
                    View dialog = windowWithText("手动分摊");
                    EditText alice = (EditText) description(dialog, "分摊金额，甲（我）");
                    EditText bob = (EditText) description(dialog, "分摊金额，乙");
                    require(bob.length() == 0, "cancelled custom amount was still filled");
                    alice.setText("36");
                    bob.setText("23");
                    require(text(dialog, "分摊合计 59.00 CNY") != null, "incorrect live total");
                    text(dialog, "完成").performClick();
                    View root = activity.getWindow().getDecorView();
                    require("59.00".contentEquals(amount(root).getText()) && !amount(root).isEnabled(),
                            "split did not populate the quick-entry amount");
                    require(description(root, "付款人，乙，点按切换") != null && description(root, "分摊方式，手动分摊").isSelected(),
                            "payment summary did not update the payer and rule");
                    text(root, "复盘").performClick();
                });
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> {
                    text(activity.getWindow().getDecorView(), "记账").performClick();
                    View root = activity.getWindow().getDecorView();
                    require("59.00".contentEquals(amount(root).getText()) && !amount(root).isEnabled() &&
                            description(root, "付款人，乙，点按切换") != null && description(root, "分摊方式，手动分摊").isSelected(),
                            "custom split draft was lost after switching tabs");
                    text(root, "保存").performClick();
                    text(activity.getWindow().getDecorView(), "复盘").performClick();
                });
                waitForText(instrumentation, activity, "1 笔");
                java.util.concurrent.atomic.AtomicBoolean hasDetails = new java.util.concurrent.atomic.AtomicBoolean();
                long deadline = SystemClock.elapsedRealtime() + 5000;
                do {
                    instrumentation.runOnMainSync(() -> {
                        View root = activity.getWindow().getDecorView();
                        hasDetails.set(recordContaining(root, "分摊：甲 36.00 · 乙 23.00") != null &&
                                text(root, "1 笔 · 1 笔待结算") != null);
                    });
                    if (!hasDetails.get()) SystemClock.sleep(40);
                } while (!hasDetails.get() && SystemClock.elapsedRealtime() < deadline);
                require(hasDetails.get(), "review lost the custom split detail or the outstanding debt count");
                LedgerStore.Summary summary = store.summary(trip.id);
                require(summary.spent.get("CNY") == 5900L && summary.teamNet.get("m1").get("CNY") == -3600L
                        && summary.teamCash.get("m2").get("CNY") == -5900L,
                        "custom split changed the total, payer cash or repayment amount");
                List<LedgerSettlement.Debt> debts = new LedgerSettlement(trip, summary).byCurrency();
                require(debts.size() == 1 && "甲".equals(debts.get(0).payer) && "乙".equals(debts.get(0).recipient)
                                && debts.get(0).amounts.equals(java.util.Collections.singletonList("36.00 CNY")),
                        "custom split reversed the repayment or changed its value");
                instrumentation.runOnMainSync(() -> {
                    clickDraftPages(activity, "旅行");
                    openTripReport(activity, trip.name);
                });
                waitForDialog(instrumentation, "旅行报告", dialog ->
                                text(dialog, "应付 -36.00 CNY") != null && text(dialog, "应收 +36.00 CNY") != null
                                        && text(dialog, "调整汇率 ›") != null,
                        "the report omitted the single-currency rate action or the custom member balances");
                clickWindow(instrumentation, "旅行报告", "返回");
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    text(root, "记账").performClick();
                    require(text(root, "多人付款") == null, "multiple payment should be inside the payer menu");
                    paymentControl(root).performClick();
                });
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> {
                    choosePopupRow("多人付款");
                });
                waitForDialog(instrumentation, "多人付款", dialog ->
                                description(dialog, "实付金额，甲（我）") instanceof EditText &&
                                description(dialog, "实付金额，乙") instanceof EditText,
                        "multiple payment sheet did not create both member amounts");
                instrumentation.runOnMainSync(() -> {
                    View dialog = windowWithText("多人付款");
                    DisplayChecks.inputAlignment(dialog, null);
                    for (String member : Arrays.asList("甲（我）", "乙")) {
                        EditText payment = (EditText) description(dialog, "实付金额，" + member);
                        payment.requestRectangleOnScreen(new Rect(0, 0, payment.getWidth(), payment.getHeight()), true);
                        require(fullyVisible(payment), member + " payment amount clipped: " + bounds(payment));
                        payment.setText(member.equals("乙") ? "400" : "600");
                    }
                    require(text(dialog, "实付合计 1000.00 CNY") != null, "multiple payment total was not displayed");
                    text(dialog, "完成").performClick();
                    View root = activity.getWindow().getDecorView();
                    require("1000.00".contentEquals(amount(root).getText()) && !amount(root).isEnabled() &&
                            description(root, "付款人，2 人付款，点按切换") != null && description(root, "分摊方式，各自承担") != null,
                            "multiple payments did not populate quick entry");
                    text(root, "旅行").performClick();
                    text(activity.getWindow().getDecorView(), "记账").performClick();
                    root = activity.getWindow().getDecorView();
                    require(description(root, "付款人，2 人付款，点按切换") != null,
                            "multi-payer draft was lost across tabs");
                    text(root, "保存").performClick();
                    text(activity.getWindow().getDecorView(), "复盘").performClick();
                });
                waitForText(instrumentation, activity, "2 笔");
                LedgerStore.Event multi = store.summary(trip.id).visible.get(0);
                require(ExpensePayments.read(multi.data).minor("m1") == 60000L &&
                        ExpensePayments.read(multi.data).minor("m2") == 40000L, "quick entry lost an actual payment");
            } finally { instrumentation.runOnMainSync(activity::finish); instrumentation.waitForIdleSync(); }
        }
    }

    static void runPlainNote(Instrumentation instrumentation) throws Exception {
        require(ExpenseCategory.fromNote("【补给】") == ExpenseCategory.SUPPLIES &&
                        "补给".equals(ExpenseCategory.visibleNote("【补给】")) &&
                        ExpenseCategory.fromNote("途中补给") == ExpenseCategory.OTHER,
                "category-only notes or untagged supplies notes were misclassified");
        Context context = instrumentation.getTargetContext();
        android.content.SharedPreferences prefs = context.getSharedPreferences("ui", 0);
        try (LedgerStore store = new LedgerStore(context)) {
            LedgerStore.Trip trip = store.createTeam("手写备注检查", Arrays.asList("甲"));
            String previous = "潮州 2027-01-16", note = "潮安 2028-02-23";
            new LedgerActions(store).expense(trip, trip.localPerson, "CNY", "12", false, previous);
            String cache = "quick_notes:" + trip.id;
            prefs.edit().putString("last_trip", trip.id).putBoolean(MainActivity.STARTUP_PERMISSIONS_REQUESTED, true)
                    .remove("note_shortcuts_removed").putString(cache, new JSONArray().put("潮汕旧备注").toString()).commit();
            Activity activity = instrumentation.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                require(prefs.getBoolean("note_shortcuts_removed", false) && !prefs.contains(cache),
                        "startup did not migrate the legacy note cache");
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    amount(root).setText("18");
                    EditText field = labeledInput(root, "备注（可选）");
                    require(field.length() == 0 && field.requestFocus(), "note was prefilled or not editable");
                    field.performClick();
                    FormInput.showSystemKeyboard(field);
                });
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    EditText field = labeledInput(root, "备注（可选）");
                    View calendar = description(root, "消费时间");
                    View camera = description(root, "拍摄小票，长按从相册选择");
                    ViewGroup row = (ViewGroup) field.getParent();
                    require(row.getChildCount() == 3 && calendar != null && calendar.getParent() == row &&
                            camera != null && camera.getParent() == row && camera.isEnabled() &&
                            camera.hasOnClickListeners() && camera.isLongClickable(),
                            "note row should contain only the field, calendar and receipt controls");
                    require(field.length() == 0 && !containsText(root, "潮州") && !containsText(root, "潮汕旧备注"),
                            "focusing the note offered a previous itinerary or cached note");
                    field.setText("潮");
                    require(!containsText(root, "潮州") && !containsText(root, "潮汕旧备注"),
                            "typing a matching prefix displayed note history");
                    field.append(note.substring(1));
                    View supplies = description(root, "分类快捷选择，补给");
                    View transit = description(root, "分类快捷选择，交通");
                    require(supplies != null && transit != null && !supplies.isSelected() && !transit.isSelected() &&
                            description(root, "分类快捷选择，住宿") != null && description(root, "分类快捷选择，餐食") != null,
                            "manual category shortcuts or unclassified state missing");
                    require(transit.performClick() && transit.isSelected() && supplies.performClick() &&
                            !transit.isSelected() && supplies.isSelected() && note.contentEquals(field.getText()),
                            "manual classification changed the text or did not replace the previous category");
                    require(description(root, "消费时间") == calendar && calendar.isEnabled() && calendar.performClick(),
                            "typed date changed or disabled the manual time picker");
                });
                clickWindow(instrumentation, "消费时间", "取消");
                instrumentation.runOnMainSync(() -> clickDraftPages(activity, "保存"));
                waitForQuickSaveButton(instrumentation, activity);
                List<LedgerStore.Event> events = store.events(trip.id);
                require(events.size() == 2 && events.stream().anyMatch(e -> previous.equals(e.data.optString("note"))) &&
                        events.stream().anyMatch(e -> ("【补给】 " + note).equals(e.data.optString("note")) &&
                                !ExpenseTime.tagged(e) && ExpenseTime.zone(e.data).isEmpty()),
                        "save changed an old record, altered the typed note, or assigned a consumption time");
                require(!prefs.contains(cache), "saving a note recreated the legacy cache");

                instrumentation.runOnMainSync(() -> clickDraftPages(activity, "复盘"));
                waitForText(instrumentation, activity, "2 笔", root -> {
                    View record = recordContaining(root, note);
                    require(record != null && record.performClick(), "saved note was not editable");
                });
                waitForDialog(instrumentation, "编辑记录", editor -> description(editor, "备注") != null,
                        "note editor did not open");
                instrumentation.runOnMainSync(() -> {
                    View editor = windowWithText("编辑记录");
                    EditText field = labeledInput(editor, "备注（可选）");
                    View supplies = description(editor, "分类快捷选择，补给");
                    require(note.contentEquals(field.getText()) && description(editor, "消费时间") != null &&
                            supplies != null && supplies.isSelected() && supplies.performClick() && !supplies.isSelected() &&
                            note.contentEquals(field.getText()), "editor did not preserve note text and manual category");
                    text(editor, "取消").performClick();
                });
            } finally {
                instrumentation.runOnMainSync(activity::finish);
                instrumentation.waitForIdleSync();
            }
        }
    }

    static void runTripStatistics(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        android.content.SharedPreferences prefs = context.getSharedPreferences("ui", 0);
        PeerProtocolChecks.Ctx other = new PeerProtocolChecks.Ctx(context);
        try (LedgerStore store = new LedgerStore(context); LedgerStore companion = new LedgerStore(other)) {
            LedgerStore.Trip trip = store.createTeam("统计界面检查", Arrays.asList("甲", "乙"));
            LedgerStore.Trip peer = companion.joinTrip(store.inviteCode(trip), "m2");
            LedgerActions actions = new LedgerActions(store);
            actions.expense(trip, trip.localPerson, "CNY", "36.50", false, "【餐食】 午餐");
            actions.expense(trip, trip.localPerson, "JPY", "200", true, "【交通】 车票");
            LedgerStore.Event meal = store.events(trip.id).stream()
                    .filter(event -> "CNY".equals(event.data.optString("currency"))).findFirst().get();
            LedgerStore.Event fare = store.events(trip.id).stream()
                    .filter(event -> "JPY".equals(event.data.optString("currency"))).findFirst().get();
            prefs.edit().putString("last_trip", trip.id).putBoolean(MainActivity.STARTUP_PERMISSIONS_REQUESTED, true)
                    .putLong("archived_at/" + trip.id, System.currentTimeMillis()).commit();
            Activity activity = instrumentation.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                waitForText(instrumentation, activity, "保存");
                TripStatistics unsynced = TripStatistics.load(context, store, trip.id);
                require(unsynced.pending && unsynced.report.records.size() == 2 &&
                                unsynced.report.records.stream().anyMatch(row -> meal.id.equals(row.id) &&
                                        "36.50 CNY".equals(row.amount) && "【餐食】 午餐".equals(row.note)) &&
                                unsynced.report.records.stream().anyMatch(row -> fare.id.equals(row.id) &&
                                        "200 JPY".equals(row.amount)),
                        "the local report omitted or duplicated unsynced expenses");
                instrumentation.runOnMainSync(() -> {
                    clickDraftPages(activity, "旅行");
                    openTripReport(activity, trip.name);
                });
                waitForDialog(instrumentation, "旅行报告", dialog ->
                                text(dialog, "含待同步账目") != null &&
                                text(dialog, "2 笔") != null && text(dialog, "导出") != null &&
                                text(dialog, "原币") != null && text(dialog, "原币").getWidth() > 0 &&
                                text(dialog, "消费分类") != null && text(dialog, "账目待同步") == null,
                        "the pending report failed to display the current local snapshot and its scope");
                instrumentation.runOnMainSync(() -> {
                    View dialog = windowWithText("旅行报告");
                    CurrencyPager pager = (CurrencyPager) description(dialog, "支出统计币种");
                    require(pager != null && "CNY".equals(pager.selectedCode()) &&
                                    reportTotalsMatch(pager, "36.50", "CNY") && text(pager, "餐食") != null &&
                                    text(pager, "交通") == null,
                            "first report page must show both CNY-only denominators");
                    pager.selectCode("JPY");
                    require("JPY".equals(pager.selectedCode()) && reportTotalsMatch(pager, "200", "JPY") &&
                                    text(pager, "交通") != null && text(pager, "餐食") == null,
                            "report JPY ratios mixed currencies or used two decimal places");
                    TextView original = text(dialog, "原币"), converted = text(dialog, "折算");
                    require(original.getParent() instanceof SelectionTrack && converted.isSelected(),
                            "member currency choices must be a draggable track");
                    SelectionTrack modes = (SelectionTrack) original.getParent();
                    for (int end : new int[]{MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP}) {
                        long down = SystemClock.uptimeMillis();
                        touchCurrency(modes, down, MotionEvent.ACTION_DOWN, "折算");
                        touchCurrency(modes, down, MotionEvent.ACTION_MOVE, "原币");
                        touchCurrency(modes, down, MotionEvent.ACTION_MOVE, "原币");
                        require(converted.isSelected() && description(dialog, "分享结算 · 折算 CNY") != null,
                                "preview changed the settlement before release");
                        touchCurrency(modes, down, end, "原币");
                        if (end == MotionEvent.ACTION_CANCEL)
                            require(converted.isSelected() && !original.isSelected(), "cancel committed member mode");
                    }
                    require(original.isSelected() && description(dialog, "分享结算 · 原币") != null &&
                                    description(dialog, "支出统计币种") == pager && "JPY".equals(pager.selectedCode()) &&
                                    reportTotalsMatch(pager, "200", "JPY"),
                            "original settlement share disagreed with member mode or recreated the expense pager");
                    require(converted.performClick() && converted.isSelected() &&
                                    description(dialog, "分享结算 · 折算 CNY") != null,
                            "tap after member currency drag did not restore converted settlement");
                });
                clickWindow(instrumentation, "旅行报告", "返回");

                PeerSync sync = transport(activity).nearby;
                teamExchange(sync, companion, peer, other);
                waitForTripConfirmation(context, store, trip.id);
                actions.editExpense(trip, meal, trip.localPerson, "CNY", "40", 0, null, "【住宿】 房费");
                actions.delete(trip, java.util.Collections.singletonList(fare.id));
                actions.expense(trip, trip.localPerson, "USD", "5", true, "未同步的支出");
                TripStatistics pending = TripStatistics.load(context, store, trip.id);
                require(pending.pending && pending.report.records.size() == 2 && pending.report.records.stream()
                                .anyMatch(row -> meal.id.equals(row.id) && "40.00 CNY".equals(row.amount) &&
                                        "【住宿】 房费".equals(row.note)) &&
                                pending.report.records.stream().anyMatch(row -> "5.00 USD".equals(row.amount)) &&
                                pending.report.records.stream().noneMatch(row -> fare.id.equals(row.id)),
                        "the pending report lost an edit, revived a deletion or omitted a new expense");
                List<LedgerSettlement.Debt> reportDebts = pending.report.settlement.byCurrency();
                require(reportDebts.size() == 1 && "乙".equals(reportDebts.get(0).payer) &&
                                "甲".equals(reportDebts.get(0).recipient) &&
                                reportDebts.get(0).amounts.equals(java.util.Collections.singletonList("20.00 CNY")) &&
                                pending.settlementShareScope().get(0).contains("待同步"),
                        "the settlement and share scope do not match the pending report");
                instrumentation.runOnMainSync(() -> {
                    openTripReport(activity, trip.name);
                    // A synchronous redraw before the asynchronous report callback must not eat the tap.
                    clickDraftPages(activity, "旅行");
                });
                waitForDialog(instrumentation, "旅行报告", dialog ->
                                text(dialog, "调整汇率 ›") != null && text(dialog, "成员结算") != null,
                        "the report omitted its member rate action");
                instrumentation.runOnMainSync(() -> {
                    View dialog = windowWithText("旅行报告");
                    View actionRow = (View) text(dialog, "调整汇率 ›").getParent();
                    require(containsText(actionRow, "结算币种 ") && actionRow.performClick(),
                            "the rate action did not open from its settlement currency row");
                });
                waitForDialog(instrumentation, "汇率设置", dialog -> text(dialog, "应用") != null &&
                        description(dialog, "选择结算币种") != null, "rate settings are missing");
                instrumentation.runOnMainSync(() -> DisplayChecks.inputAlignment(windowWithText("汇率设置"), null));
                clickWindow(instrumentation, "汇率设置", "取消");
                instrumentation.runOnMainSync(() -> {
                    View window = windowWithText("旅行报告");
                    View share = window == null ? null : text(window, "分享结算");
                    require(share != null, "the report has no share button");
                    ViewGroup footerParent = (ViewGroup) share.getParent();
                    require(footerParent.getChildAt(footerParent.getChildCount() - 1) == share,
                            "the share button is not at the report's bottom");
                    description(window, "返回").performClick();
                });

                teamExchange(sync, companion, peer, other);
                waitForTripConfirmation(context, store, trip.id);
                TripStatistics confirmed = TripStatistics.load(context, store, trip.id);
                require(!confirmed.pending && confirmed.report.records.size() == 2 && confirmed.report.records.stream()
                                .anyMatch(row -> "40.00 CNY".equals(row.amount) && "【住宿】 房费".equals(row.note)) &&
                                confirmed.report.records.stream().anyMatch(row -> "5.00 USD".equals(row.amount)) &&
                                confirmed.report.records.stream().noneMatch(row -> fare.id.equals(row.id)),
                        "stats did not incorporate the confirmed edit, deletion and new expense");
                instrumentation.runOnMainSync(() -> clickDraftPages(activity, "记账"));
                waitForText(instrumentation, activity, "保存");
            } finally {
                instrumentation.runOnMainSync(activity::finish);
                instrumentation.waitForIdleSync();
            }
        } finally { other.cleanup(); }
    }

    private static boolean reportTotalsMatch(View pager, String amount, String code) {
        String value = amount + " " + code;
        View categories = description(pager, "消费分类，共 " + value);
        View types = description(pager, "支出类型，共 " + value);
        return categories instanceof TextView && types instanceof TextView && categories != types
                && value.contentEquals(((TextView) categories).getText())
                && code.contentEquals(((TextView) types).getText());
    }

    private static void openTripReport(Activity activity, String tripName) {
        View card = text(activity.getWindow().getDecorView(), tripName);
        while (card != null && !(card instanceof TripCard) && card.getParent() instanceof View)
            card = (View) card.getParent();
        View action = card instanceof TripCard ? description(card, "查看报告，" + tripName) : null;
        require(action instanceof TextView && "报告".contentEquals(((TextView) action).getText())
                        && action.getVisibility() == View.VISIBLE && action.performClick(),
                "trip card did not directly open its own statistics");
    }

    private static void waitForTripConfirmation(Context context, LedgerStore store, String tripId) {
        long deadline = SystemClock.elapsedRealtime() + 5000L;
        do {
            LedgerStore.Snapshot snapshot = store.snapshot(tripId);
            if (SyncEngine.confirmedThrough(context, store, snapshot.trip) >= snapshot.syncPoint.row) return;
            SystemClock.sleep(60);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("peer acknowledgement did not reach the last local operation");
    }

    private static void clickWindow(Instrumentation instrumentation, String anchor, String action) {
        long deadline = SystemClock.elapsedRealtime() + 5000;
        java.util.concurrent.atomic.AtomicBoolean clicked = new java.util.concurrent.atomic.AtomicBoolean();
        do {
            instrumentation.runOnMainSync(() -> {
                View window = windowWithText(anchor);
                View target = window == null ? null : "返回".equals(action) ? description(window, action) : text(window, action);
                if (target != null) clicked.set(target.performClick());
            });
            if (clicked.get()) {
                instrumentation.waitForIdleSync();
                return;
            }
            SystemClock.sleep(60);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("missing " + action + " in " + anchor);
    }

    static void runLedgerBackup(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        try (LedgerStore store = new LedgerStore(context)) {
            LedgerStore.Trip trip = store.createTeam("备份检查", Arrays.asList("甲", "乙"));
            LedgerActions actions = new LedgerActions(store);
            actions.expense(trip, "m1", "CNY", "12", false, "原备注");
            LedgerStore.Event original = store.summary(trip.id).visible.get(0);
            actions.editExpense(trip, original, "m1", "CNY", "15", 0, null, "修订\n备注");
            actions.delete(trip, java.util.Collections.singletonList(original.id));
            actions.cash(trip, "m1", "USD", "25");
            List<LedgerStore.Event> operations = store.events(trip.id);
            context.getSharedPreferences("ui", 0).edit().putString("last_trip", trip.id)
                    .putBoolean(MainActivity.STARTUP_PERMISSIONS_REQUESTED, true).commit();
            Activity activity = instrumentation.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            java.io.File file = java.io.File.createTempFile("ride-backup-", ".rlbackup.txt", context.getCacheDir());
            android.content.IntentFilter createDocument = new android.content.IntentFilter(Intent.ACTION_CREATE_DOCUMENT);
            createDocument.addCategory(Intent.CATEGORY_OPENABLE);
            createDocument.addDataType("text/plain");
            Instrumentation.ActivityMonitor picker = instrumentation.addMonitor(createDocument, new Instrumentation.ActivityResult(
                    Activity.RESULT_OK, new Intent().setData(android.net.Uri.fromFile(file))), true);
            try {
                instrumentation.runOnMainSync(() -> text(activity.getWindow().getDecorView(), "复盘").performClick());
                waitForText(instrumentation, activity, "1 笔");
                instrumentation.runOnMainSync(() -> text(activity.getWindow().getDecorView(), "查看全部").performClick());
                waitForText(instrumentation, activity, "全部记录");
                chooseExport(instrumentation, activity, "账本备份");
                long deadline = SystemClock.elapsedRealtime() + 5000;
                String contents;
                do {
                    contents = new String(java.nio.file.Files.readAllBytes(file.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                    if (contents.contains("\"sha256\"") && contents.endsWith("\n")) break;
                    SystemClock.sleep(40);
                } while (SystemClock.elapsedRealtime() < deadline);
                String[] lines = contents.split("\n");
                require(picker.getHits() == 1 && lines.length == operations.size() + 2 &&
                        LedgerBackup.isBackupName("trip.RLBACKUP") && !LedgerBackup.isBackupName("trip.txt"),
                        "backup did not use the existing picker or omitted operations");
                JSONObject header = new JSONObject(lines[0]);
                require(header.getInt("version") == 1 && header.getString("tripId").equals(trip.id) &&
                        header.getInt("operations") == 4 && header.getJSONObject("members").getString("m1").equals("甲") &&
                        !contents.contains(trip.secret), "backup metadata is missing or contains credentials");
                for (int i = 0; i < operations.size(); i++)
                    require(PeerWire.canonical(new JSONObject(lines[i + 1])).equals(PeerWire.canonical(operations.get(i).json())),
                            "backup changed an operation, its timestamp, or its payload");
                String payload = contents.substring(0, contents.length() - lines[lines.length - 1].length() - 1);
                byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                StringBuilder hex = new StringBuilder();
                for (byte value : hash) hex.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
                require(new JSONObject(lines[lines.length - 1]).getString("sha256").contentEquals(hex),
                        "backup checksum does not match the exported bytes");
            } finally {
                instrumentation.removeMonitor(picker);
                file.delete();
                instrumentation.runOnMainSync(activity::finish);
                instrumentation.waitForIdleSync();
            }
        }
    }

    static void runRecordEdit(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        PeerProtocolChecks.Ctx other = new PeerProtocolChecks.Ctx(context);
        try (LedgerStore local = new LedgerStore(context); LedgerStore remote = new LedgerStore(other)) {
            LedgerStore.Trip trip = local.createTeam("编辑记录测试", Arrays.asList("甲", "乙"));
            LedgerStore.Trip peer = remote.joinTrip(local.inviteCode(trip), "m2");
            LedgerActions entries = new LedgerActions(local);
            entries.expense(trip, "m1", "CNY", "36", false, "骑行午饭");
            LedgerStore.Event original = local.events(trip.id).get(0);
            context.getSharedPreferences("ui", 0).edit().putString("last_trip", trip.id)
                    .putBoolean(MainActivity.STARTUP_PERMISSIONS_REQUESTED, true).commit();
            Activity activity = instrumentation.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                PeerSync sync = transport(activity).nearby;
                teamExchange(sync, remote, peer, other);
                instrumentation.runOnMainSync(() -> text(activity.getWindow().getDecorView(), "复盘").performClick());
                waitForText(instrumentation, activity, "1 笔");
                instrumentation.runOnMainSync(() -> require(
                        recordContaining(activity.getWindow().getDecorView(), "骑行午饭").performClick(), "record was not editable"));
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> {
                    View editor = windowWithText("编辑记录");
                    require(editor != null, "edit sheet did not open");
                    DisplayChecks.inputAlignment(editor, null);
                    EditText amount = labeledInput(editor, "支付金额");
                    require("36.00".contentEquals(amount.getText()), "editor did not load original amount");
                    amount.setText("59");
                    text(editor, "保存").performClick();
                });
                waitForRecordStatus(instrumentation, activity, "59.00 CNY", true);
                LedgerStore.Event updated = local.summary(trip.id).visible.get(0);
                require(updated.id.equals(original.id) && updated.at == original.at, "edit changed stable identity or time");
                require(remote.summary(peer.id).spent.get("CNY") == 3600, "offline edit reached the remote ledger prematurely");
                teamExchange(sync, remote, peer, other);
                teamExchange(sync, remote, peer, other);
                require(remote.summary(peer.id).visible.size() == 1 && remote.summary(peer.id).spent.get("CNY") == 5900 &&
                        remote.events(peer.id).size() == 2, "edit did not converge or replay created another record");
            } finally {
                instrumentation.runOnMainSync(activity::finish);
                instrumentation.waitForIdleSync();
            }
        } finally { other.cleanup(); }
    }

    static void runRecordDeletion(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        PeerProtocolChecks.Ctx other = new PeerProtocolChecks.Ctx(context);
        try (LedgerStore local = new LedgerStore(context); LedgerStore remote = new LedgerStore(other)) {
            LedgerStore.Trip trip = local.createTeam("批量删除测试", Arrays.asList("甲", "乙"));
            LedgerStore.Trip peer = remote.joinTrip(local.inviteCode(trip), "m2");
            LedgerActions entries = new LedgerActions(local);
            entries.expense(trip, trip.localPerson, "CNY", "1", false, "离线删除甲");
            entries.expense(trip, trip.localPerson, "CNY", "2", false, "离线删除乙");
            entries.expense(trip, trip.localPerson, "CNY", "3", false, "保留这笔");
            context.getSharedPreferences("ui", 0).edit().putString("last_trip", trip.id)
                    .putBoolean(MainActivity.STARTUP_PERMISSIONS_REQUESTED, true).commit();
            Activity activity = instrumentation.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                PeerSync sync = transport(activity).nearby;
                teamExchange(sync, remote, peer, other);
                require(remote.summary(peer.id).visible.size() == 3, "fixture did not sync initial records");
                instrumentation.runOnMainSync(() -> text(activity.getWindow().getDecorView(), "复盘").performClick());
                waitForText(instrumentation, activity, "3 笔");
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    require(description(root, "更多操作") == null && !recordContaining(root, "离线删除甲").isLongClickable(),
                            "recent records exposed a delete action");
                    text(root, "查看全部").performClick();
                });
                waitForText(instrumentation, activity, "全部记录");
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    require(!recordCheckBox(root, "离线删除甲").isShown(), "checkbox appeared before the trash action");
                    require(description(root, "更多操作").performClick(), "bulk menu missing");
                });
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> choosePopupRow("批量删除"));
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    require(!text(root, "删除").isEnabled(), "delete enabled with an empty selection");
                    recordCheckBox(root, "离线删除甲").performClick();
                    recordCheckBox(root, "离线删除乙").performClick();
                    require(text(root, "已选 2 笔") != null && text(root, "删除").performClick(),
                            "checkbox selection did not enable bulk deletion");
                });
                instrumentation.waitForIdleSync();
                require(local.summary(trip.id).visible.size() == 3, "records were deleted before confirmation");
                instrumentation.runOnMainSync(() -> {
                    View confirmation = windowWithText("删除所选记录？");
                    require(confirmation != null, "delete confirmation missing");
                    text(confirmation, "取消").performClick();
                });
                instrumentation.waitForIdleSync();
                require(local.summary(trip.id).visible.size() == 3, "cancelled deletion changed the ledger");
                instrumentation.runOnMainSync(() -> text(activity.getWindow().getDecorView(), "删除").performClick());
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> text(windowWithText("删除所选记录？"), "删除").performClick());
                waitForText(instrumentation, activity, "1 笔");
                instrumentation.runOnMainSync(() -> require(text(activity.getWindow().getDecorView(), "全部记录") != null,
                        "confirming deletion closed the full list"));

                require(local.summary(trip.id).visible.size() == 1 && local.summary(trip.id).spent.get("CNY") == 300L,
                        "offline deletion did not update the local review");
                require(remote.summary(peer.id).visible.size() == 3, "remote ledger changed without a connection");
                teamExchange(sync, remote, peer, other);
                require(remote.summary(peer.id).visible.size() == 1 && remote.summary(peer.id).spent.get("CNY") == 300L,
                        "reconnection did not apply both deletions on the other device");
                teamExchange(sync, remote, peer, other);
                require(local.events(trip.id).size() == 5 && remote.events(peer.id).size() == 5 &&
                        remote.summary(peer.id).visible.size() == 1, "replay duplicated or restored deleted records");
            } finally {
                instrumentation.runOnMainSync(activity::finish);
                instrumentation.waitForIdleSync();
            }
        } finally { other.cleanup(); }
    }

    private static android.widget.CheckBox recordCheckBox(View root, String note) {
        if (root instanceof android.widget.CheckBox && root.getContentDescription() != null &&
                root.getContentDescription().toString().contains(note)) return (android.widget.CheckBox) root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                android.widget.CheckBox match = recordCheckBox(group.getChildAt(i), note);
                if (match != null) return match;
            }
        }
        return null;
    }

    static void runRosterRefresh(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        PeerProtocolChecks.Ctx other = new PeerProtocolChecks.Ctx(context);
        try (LedgerStore store = new LedgerStore(context); LedgerStore companion = new LedgerStore(other)) {
            LedgerStore.Trip trip = store.createOpenTeam("名单刷新", "甲", 2);
            String teammate = "同行乙的超长昵称";
            LedgerStore.Trip peer = companion.joinTrip(store.inviteCode(trip), teammate);
            context.getSharedPreferences("ui", 0).edit().putString("last_trip", trip.id)
                    .putBoolean(MainActivity.STARTUP_PERMISSIONS_REQUESTED, true).commit();
            Activity activity = instrumentation.startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    amount(root).setText("36.23");
                    labeledInput(root, "备注（可选）").setText("路上的午饭");
                    paymentControl(root).performClick();
                });
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> {
                    choosePopupRow(trip.nameOf(trip.member(1)));
                    description(activity.getWindow().getDecorView(), "分摊方式，手动分摊").performClick();
                });
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> {
                    View dialog = windowWithText("手动分摊");
                    EditText share = (EditText) description(dialog, "分摊金额，" + trip.nameOf(trip.member(1)));
                    require(share != null, "unregistered teammate did not have a share field");
                    DisplayChecks.inputAlignment(dialog, null);
                    share.setText("8");
                });
                teamExchange(transport(activity).nearby, companion, peer, other);
                long rosterDeadline = SystemClock.elapsedRealtime() + 5000;
                java.util.concurrent.atomic.AtomicBoolean rosterUpdated = new java.util.concurrent.atomic.AtomicBoolean();
                do {
                    instrumentation.runOnMainSync(() -> {
                        View dialog = windowWithText("手动分摊");
                        EditText share = dialog == null ? null : (EditText) description(dialog, "分摊金额，" + teammate);
                        rosterUpdated.set(share != null && "8".contentEquals(share.getText()) &&
                                description(activity.getWindow().getDecorView(), "付款人，" + teammate + "，点按切换") != null);
                    });
                    if (!rosterUpdated.get()) SystemClock.sleep(40);
                } while (!rosterUpdated.get() && SystemClock.elapsedRealtime() < rosterDeadline);
                instrumentation.runOnMainSync(() -> {
                    require(rosterUpdated.get(), "roster refresh lost the selected payer or the open share field");
                    text(windowWithText("手动分摊"), "取消").performClick();
                });
                instrumentation.waitForIdleSync();
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    require("36.23".contentEquals(amount(root).getText()) &&
                            "路上的午饭".contentEquals(labeledInput(root, "备注（可选）").getText()) &&
                            description(root, "付款人，" + teammate + "，点按切换") != null &&
                            description(root, "分摊方式，全员平摊").isSelected(),
                            "roster refresh reset the draft or selected member");
                    text(root, "复盘").performClick();
                });
                waitForText(instrumentation, activity, "旅行记录");
                String badgeDescription = teammate + "刚通过Wi-Fi确认连通。点击重新连接";
                awaitBadge(instrumentation, activity, badgeDescription, 3000);
                instrumentation.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    TextView badge = (TextView) description(root, badgeDescription);
                    require(badge != null && badge.getText().toString().contains("同行乙的超长…"),
                            "review badge did not show the authenticated teammate with a shortened label");
                    require(badge.performLongClick(), "review badge did not open sync details on long press");
                });
                waitForDialog(instrumentation, "复制", dialog -> text(dialog, teammate) != null &&
                                containsText(dialog, "上次核对") && containsText(dialog, "Wi-Fi"),
                        "sync details did not show full name and verified Wi-Fi check");
                instrumentation.runOnMainSync(() -> {
                    View dialog = windowWithText("复制");
                    require(description(activity.getWindow().getDecorView(), badgeDescription) != null,
                            "opening details also triggered a reconnect");
                    text(dialog, "关闭").performClick();
                });
                PeerSync sync = transport(activity).nearby;
                teamExchange(sync, companion, peer, other, PeerRoutePolicy.Channel.HOTSPOT);
                awaitBadge(instrumentation, activity, teammate + "刚通过热点确认连通。点击重新连接", 3000);
                checkBadgeFallback(instrumentation, activity, sync, trip, companion, peer, other, teammate, badgeDescription);
            } finally {
                instrumentation.runOnMainSync(activity::finish);
                instrumentation.waitForIdleSync();
            }
        } finally { other.cleanup(); }
    }

    private static void checkBadgeFallback(Instrumentation instrumentation, Activity activity, PeerSync sync,
                                           LedgerStore.Trip trip, LedgerStore companion, LedgerStore.Trip peer,
                                           Context other, String teammate, String wifiBadge) throws Exception {
        Team.Identity identity = Team.Identity.load(other);
        String route = TeamProtocol.routeId(trip.team, identity.deviceId);
        java.util.concurrent.atomic.AtomicBoolean wifiDown = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger failedWifiDials = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger bluetoothDials = new java.util.concurrent.atomic.AtomicInteger();
        try (ServerSocket listener = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread server = new Thread(() -> {
                while (!listener.isClosed()) {
                    try (Socket socket = listener.accept()) {
                        socket.setSoTimeout(8000);
                        new TeamProtocol(companion, peer, identity, QUIET, () -> { }).accept(
                                new PeerWire(socket.getInputStream(), socket.getOutputStream(), () -> { }));
                    } catch (Exception error) {
                        if (listener.isClosed()) return;
                        android.util.Log.e("RideLedgerTest", "Fixture peer exchange failed", error);
                    }
                }
            }, "badge-test-peer");
            server.setDaemon(true);
            server.start();
            try {
                sync.offer(new PeerRoutePolicy.Endpoint("wifi:badge-test", PeerRoutePolicy.Channel.WIFI, route, true, () -> {
                    if (wifiDown.get()) {
                        failedWifiDials.incrementAndGet();
                        throw new java.io.IOException("Simulated Wi-Fi isolation");
                    }
                    return openBadgeTestSocket(listener);
                }));
                // A newly advertised route may deliberately yield 3.5 s before the first dial.
                // Allow the same handshake budget as the subsequent Bluetooth route.
                awaitBadge(instrumentation, activity, wifiBadge, 7000);
                sync.offer(new PeerRoutePolicy.Endpoint("bluetooth:badge-test", PeerRoutePolicy.Channel.BLUETOOTH, route, true, () -> {
                    bluetoothDials.incrementAndGet();
                    return openBadgeTestSocket(listener);
                }));
                LedgerStore.Trip registered = companion.getTrip(peer.id);
                new LedgerActions(companion).cash(registered, registered.localPerson, "CNY", "17.29");
                wifiDown.set(true);
                clickBadgeAndExpectSearch(instrumentation, activity, wifiBadge);
                String bluetoothBadge = teammate + "刚通过蓝牙确认连通。点击重新连接";
                awaitBadge(instrumentation, activity, bluetoothBadge, 7000);
                waitForText(instrumentation, activity, "1 笔");
                require(failedWifiDials.get() > 0 && bluetoothDials.get() > 0,
                        "refresh did not attempt Wi-Fi then fall back to Bluetooth");
                int previousDials = bluetoothDials.get();
                clickBadgeAndExpectSearch(instrumentation, activity, bluetoothBadge);
                awaitBadge(instrumentation, activity, bluetoothBadge, 7000);
                require(bluetoothDials.get() > previousDials, "a second tap reused an old contact without searching");
                String offlineBadge = "无连接。点击重新连接";
                awaitBadge(instrumentation, activity, offlineBadge, PeerPresence.RECENT_MILLIS + 6000);
                listener.close();
                clickBadgeAndExpectSearch(instrumentation, activity, offlineBadge);
                awaitBadge(instrumentation, activity, offlineBadge, 8000);
            } finally {
                listener.close();
                server.join(3000);
            }
        }
    }

    private static void clickBadgeAndExpectSearch(Instrumentation instrumentation, Activity activity, String current) {
        instrumentation.runOnMainSync(() -> {
            View root = activity.getWindow().getDecorView();
            View badge = description(root, current);
            require(badge instanceof ConnectionBadge && badge.getBackground() == null,
                    "review connection status should sit directly on the page");
            require(((ConnectionBadge) badge).getMinHeight() >= new LedgerStyle(activity).dp(48)
                            && badge.isLongClickable(),
                    "inline connection status lost its touch target or details gesture");
            require(badge.performClick(), "review badge could not request a reconnection");
            require(description(root, "正在查找队友。点击重新连接") == badge,
                    "review badge did not immediately replace the previous status with searching");
        });
    }

    private static final PeerProtocol.Listener QUIET = new PeerProtocol.Listener() {
        @Override public void authenticated(String id) { }
        @Override public void stored(int count) { }
    };

    private static PeerConnection openBadgeTestSocket(ServerSocket listener) throws Exception {
        Socket socket = new Socket("127.0.0.1", listener.getLocalPort());
        try {
            socket.setSoTimeout(8000);
            return new PeerConnection(socket.getInputStream(), socket.getOutputStream(), socket, null);
        } catch (Exception error) {
            socket.close();
            throw error;
        }
    }

    private static void awaitBadge(Instrumentation instrumentation, Activity activity, String expected, long timeout) {
        long deadline = SystemClock.elapsedRealtime() + timeout;
        java.util.concurrent.atomic.AtomicBoolean matched = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<String> current = new java.util.concurrent.atomic.AtomicReference<>();
        do {
            instrumentation.runOnMainSync(() -> {
                ConnectionBadge badge = connectionBadge(activity.getWindow().getDecorView());
                current.set(badge == null ? "<missing>" : String.valueOf(badge.getContentDescription()));
                matched.set(badge != null && badge.isShown() && expected.equals(current.get()));
            });
            if (matched.get()) return;
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("connection badge did not show " + expected + ", actual=" + current.get()
                + ", at=" + new Throwable().getStackTrace()[1]);
    }

    private static ConnectionBadge connectionBadge(View root) {
        if (root instanceof ConnectionBadge) return (ConnectionBadge) root;
        if (root instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) root;
            for (int i = 0; i < parent.getChildCount(); i++) {
                ConnectionBadge found = connectionBadge(parent.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void choosePopupRow(String label) {
        View popup = windowWithText(label);
        View row = text(popup, label);
        while (row != null && row.getParent() instanceof View && !(row.getParent() instanceof android.widget.ListView))
            row = (View) row.getParent();
        require(row != null && row.getParent() instanceof android.widget.ListView, "payer menu choice missing: " + label);
        android.widget.ListView list = (android.widget.ListView) row.getParent();
        int position = list.getPositionForView(row);
        require(position >= 0 && list.performItemClick(row, position, list.getItemIdAtPosition(position)),
                "payer menu choice did not apply: " + label);
    }

    private static View paymentControl(View root) {
        View label = text(root, "付款人");
        View row = label == null ? null : (View) label.getParent();
        if (row instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) row;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (child != label && child.isClickable()) return child;
            }
        }
        throw new AssertionError("missing quick-entry payer capsule");
    }

    private static void checkRecordExpansion(Instrumentation instrumentation, Activity activity,
                                             LedgerStore store, LedgerStore.Trip trip, PeerSync sync,
                                             LedgerStore companion, LedgerStore.Trip peer, Context other) throws Exception {
        JSONArray events = new JSONArray();
        long start = System.currentTimeMillis();
        for (int i = 1; i <= 65; i++) {
            events.put(new LedgerStore.Event(java.util.UUID.randomUUID().toString(), trip.id, "expense", start + i,
                    new JSONObject().put("payer", trip.localPerson).put("currency", "CNY").put("amount", 100)
                            .put("mode", "personal").put("shares", trip.team.shares(100, trip.localPerson, true))
                            .put("note", "展开测试#" + i)).json());
        }
        store.mergeStrict(trip.id, events);
        instrumentation.runOnMainSync(() -> text(activity.getWindow().getDecorView(), "复盘").performClick());
        waitForText(instrumentation, activity, "70 笔");
        instrumentation.runOnMainSync(() -> {
            View root = activity.getWindow().getDecorView();
            View newest = recordContaining(root, "展开测试#65");
            View fifth = recordContaining(root, "展开测试#61");
            require(newest != null && fifth != null && recordContaining(root, "展开测试#60") == null,
                    "review did not start with the five most recent records");
            ViewGroup records = (ViewGroup) newest.getParent();
            require(records.indexOfChild(newest) == 0 && records.indexOfChild(fifth) == 4 &&
                    containsText(root, "笔待结算"), "recent records were out of order or settlement was missing");
            require(text(root, "显示更多").performClick(), "expand action missing");
        });
        instrumentation.waitForIdleSync();
        instrumentation.runOnMainSync(() -> {
            View root = activity.getWindow().getDecorView();
            TextView title = text(root, "全部记录");
            require(title != null, "all records overlay did not open");
            ViewGroup overlay = (ViewGroup) title.getParent().getParent();
            android.widget.ListView list = (android.widget.ListView) overlay.getChildAt(overlay.getChildCount() - 1);
            Rect panelBounds = new Rect(), navBounds = new Rect();
            overlay.getGlobalVisibleRect(panelBounds);
            ((View) text(root, "记账").getParent()).getGlobalVisibleRect(navBounds);
            require(panelBounds.height() > 0 && navBounds.height() > 0 && panelBounds.bottom <= navBounds.top &&
                            navBounds.top - panelBounds.bottom <= new LedgerStyle(activity).dp(LedgerStyle.CONTROL_GAP) &&
                            fullyVisible(text(overlay, "导出")) && fullyVisible(description(overlay, "返回")),
                    "overlay covered navigation or clipped its actions: " + panelBounds + " / " + navBounds);
            require(list.getCount() == 70 && list.getChildCount() < list.getCount() &&
                    ((LedgerReview.Row) list.getItemAtPosition(0)).label.endsWith("展开测试#65") &&
                    ((LedgerReview.Row) list.getItemAtPosition(10)).label.endsWith("展开测试#55"),
                    "overlay did not expose the full chronological list");
            list.setSelection(list.getCount() - 1);
        });
        instrumentation.waitForIdleSync();
        companion.add(peer.id, "topup", new JSONObject().put("person", peer.localPerson)
                .put("currency", "USD").put("amount", 12345).put("note", "弹层打开后收到"));
        teamExchange(sync, companion, peer, other);
        waitForText(instrumentation, activity, "71 笔");
        instrumentation.runOnMainSync(() -> {
            View root = activity.getWindow().getDecorView();
            require(text(root, "全部记录") != null && description(root, "返回") != null,
                    "receiving records closed the history overlay");
        });
        java.io.File export = java.io.File.createTempFile("ride-records-", ".txt", activity.getCacheDir());
        android.content.IntentFilter createDocument = new android.content.IntentFilter(Intent.ACTION_CREATE_DOCUMENT);
        createDocument.addCategory(Intent.CATEGORY_OPENABLE);
        createDocument.addDataType("text/plain");
        Instrumentation.ActivityMonitor picker = instrumentation.addMonitor(createDocument,
                new Instrumentation.ActivityResult(Activity.RESULT_OK, new Intent().setData(android.net.Uri.fromFile(export))), true);
        try {
            chooseExport(instrumentation, activity, "文本日志");
            long deadline = SystemClock.elapsedRealtime() + 5000;
            String contents;
            do {
                contents = new String(java.nio.file.Files.readAllBytes(export.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                int details = contents.indexOf("逐笔明细");
                if (details >= 0 && contents.indexOf("5.00 USD", details) >= 0) break;
                SystemClock.sleep(40);
            } while (SystemClock.elapsedRealtime() < deadline);
            int details = contents.indexOf("逐笔明细");
            int newest = contents.indexOf("展开测试#65", details);
            int older = contents.indexOf("展开测试#55", details);
            require(picker.getHits() == 1 && contents.contains("消费分类") && contents.contains("弹层打开后收到") &&
                    details >= 0 && newest > details && older > newest && contents.indexOf("5.00 USD", details) > older,
                    "report export omitted statistics or changed record order");
        } finally {
            instrumentation.removeMonitor(picker);
            export.delete();
        }
        java.io.File csv = java.io.File.createTempFile("ride-records-", ".csv", activity.getCacheDir());
        android.content.IntentFilter createCsv = new android.content.IntentFilter(Intent.ACTION_CREATE_DOCUMENT);
        createCsv.addCategory(Intent.CATEGORY_OPENABLE);
        createCsv.addDataType("text/csv");
        Instrumentation.ActivityMonitor csvPicker = instrumentation.addMonitor(createCsv,
                new Instrumentation.ActivityResult(Activity.RESULT_OK, new Intent().setData(android.net.Uri.fromFile(csv))), true);
        try {
            chooseExport(instrumentation, activity, "CSV 日志");
            long deadline = SystemClock.elapsedRealtime() + 5000;
            String contents;
            do {
                contents = new String(java.nio.file.Files.readAllBytes(csv.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                if (contents.split("\r\n").length == 72) break;
                SystemClock.sleep(40);
            } while (SystemClock.elapsedRealtime() < deadline);
            require(csvPicker.getHits() == 1 && contents.startsWith("\ufeff记账时间,类型,分类,币种,金额,") &&
                            contents.split("\r\n").length == 72 && contents.contains("弹层打开后收到"),
                    "CSV job omitted records outside the visible page, or did not use the CSV document picker");
        } finally {
            instrumentation.removeMonitor(csvPicker);
            csv.delete();
        }
        instrumentation.runOnMainSync(() -> {
            View root = activity.getWindow().getDecorView();
            require(description(root, "返回").performClick() && text(root, "全部记录") == null &&
                    containsText(root, "笔待结算") && text(root, "显示更多") != null,
                    "exit did not return to the review preview");
        });
    }

    private static void chooseExport(Instrumentation instrumentation, Activity activity, String format) {
        instrumentation.runOnMainSync(() ->
                require(text(activity.getWindow().getDecorView(), "导出").performClick(), "export action missing"));
        instrumentation.waitForIdleSync();
        instrumentation.runOnMainSync(() -> {
            View dialog = windowWithText(format);
            View row = dialog == null ? null : text(dialog, format);
            while (row != null && row.getParent() instanceof View &&
                    !(row.getParent() instanceof android.widget.ListView)) row = (View) row.getParent();
            require(row != null && row.getParent() instanceof android.widget.ListView, "export format missing: " + format);
            android.widget.ListView list = (android.widget.ListView) row.getParent();
            int position = list.getPositionForView(row);
            require(list.performItemClick(row, position, list.getItemIdAtPosition(position)), "export format not selectable");
        });
    }

    static void checkSyncDetailWarnings() {
        PeerRoutePolicy.Channel bluetooth = PeerRoutePolicy.Channel.BLUETOOTH;
        PeerPresence.Link recent = new PeerPresence.Link("m2", bluetooth, false);
        SyncEngine.Failure probe = new SyncEngine.Failure(SyncEngine.FailureStage.CONNECT, PeerRoutePolicy.Channel.WIFI);
        SyncEngine.Failure receipt = new SyncEngine.Failure(SyncEngine.FailureStage.RECEIPTS, PeerRoutePolicy.Channel.WIFI);
        SyncEngine.Failure dropped = new SyncEngine.Failure(SyncEngine.FailureStage.CONNECT, bluetooth);
        require(new SyncEngine.PeerDetail("乙", true, false, recent, 0, 1, bluetooth, probe).failure == null,
                "an alternate connection probe overshadowed the verified ledger");
        require(new SyncEngine.PeerDetail("乙", true, false, recent, 1, 1, bluetooth, probe).failure == probe &&
                        new SyncEngine.PeerDetail("乙", true, false, null, 0, 1, bluetooth, probe).failure == probe &&
                        new SyncEngine.PeerDetail("乙", true, false, recent, 0, 0, null, probe).failure == probe,
                "an unconfirmed or disconnected peer lost its connection warning");
        require(new SyncEngine.PeerDetail("乙", true, false, recent, 0, 1, bluetooth, receipt).failure == receipt &&
                        new SyncEngine.PeerDetail("乙", true, false, recent, 0, 1, bluetooth, dropped).failure == dropped,
                "receipt failures or failures on the verified channel should remain visible");
    }

    // The heading and its trailing action share a row inside the section.
    private static ViewGroup reviewSection(View root, String title) {
        TextView label = text(root, title);
        android.view.ViewParent card = label == null ? null : label.getParent();
        while (card instanceof View && ((View) card).getBackground() == null) card = card.getParent();
        require(card instanceof ViewGroup && card != root, "review section missing: " + title);
        return (ViewGroup) card;
    }

    static void checkCashCurrencyStrip(android.content.Context activity) {
        LedgerStyle style = new LedgerStyle(activity);
        List<String> codes = Arrays.asList("CNY", "USD", "EUR", "JPY", "GBP", "THB");
        for (int count : new int[]{2, 5, 6}) {
            List<String> changes = new java.util.ArrayList<>();
            CashCurrencyStrip strip = new CashCurrencyStrip(activity, style, codes.subList(0, count), changes::add);
            FrameLayout host = new FrameLayout(activity);
            host.addView(strip, -1, -2);
            int available = 10 * style.dp(56); // Exact halves and fifths at any density.
            int width = available + strip.getPaddingLeft() + strip.getPaddingRight();
            host.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED);
            host.layout(0, 0, width, host.getMeasuredHeight());
            int slot = available / Math.min(count, 5);
            for (int i = 0; i < count; i++)
                require(text(strip, codes.get(i)).getWidth() == slot, "unequal cash currency tabs for " + count + " currencies");
            strip.scrollTo(width, 0);
            require(strip.getScrollX() == (count > 5 ? slot : 0), "unexpected cash currency scroll range for " + count);
            if (count < 6) {
                TextView first = text(strip, "CNY"), second = text(strip, "USD");
                long down = SystemClock.uptimeMillis();
                touchCurrency(strip, down, MotionEvent.ACTION_DOWN, "CNY");
                touchCurrency(strip, down, MotionEvent.ACTION_MOVE, "USD");
                require(second.getCurrentTextColor() == style.primary && first.isSelected() && changes.isEmpty(),
                        "cash currency moved before release with " + count + " tabs");
                touchCurrency(strip, down, MotionEvent.ACTION_UP, "CNY");
                require(first.isSelected() && first.getCurrentTextColor() == style.primary && changes.isEmpty(),
                        "release back on the original currency committed a stale preview");

                down = SystemClock.uptimeMillis();
                touchCurrency(strip, down, MotionEvent.ACTION_DOWN, "CNY");
                touchCurrency(strip, down, MotionEvent.ACTION_MOVE, "USD");
                second.setEnabled(false);
                touchCurrency(strip, down, MotionEvent.ACTION_UP, "USD");
                require(first.isSelected() && !second.isSelected() && first.getCurrentTextColor() == style.primary
                                && changes.isEmpty(), "disabled currency did not restore the previous selection");
                second.setEnabled(true);

                // Catch touches on the rounded inset just outside the first tab's own bounds.
                down = SystemClock.uptimeMillis();
                for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP}) {
                    float x = strip.getPaddingLeft() / 2f + (action == MotionEvent.ACTION_DOWN ? 0 : slot);
                    MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                            x, strip.getHeight() / 2f, 0);
                    try { strip.dispatchTouchEvent(event); }
                    finally { event.recycle(); }
                }
                require(second.isSelected() && changes.equals(Arrays.asList("USD")),
                        "cash thumb inset did not allow a single-step drag with " + count + " tabs");
                continue;
            }
            strip.scrollTo(0, 0);
            for (int end : new int[]{MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP}) {
                long down = SystemClock.uptimeMillis();
                touchCurrency(strip, down, MotionEvent.ACTION_DOWN, "CNY");
                touchCurrency(strip, down, MotionEvent.ACTION_MOVE, "USD");
                touchCurrency(strip, down, MotionEvent.ACTION_MOVE, "JPY");
                require(changes.isEmpty() && text(strip, "CNY").isSelected() &&
                        text(strip, "JPY").getCurrentTextColor() == style.primary,
                        "currency drag did not preview independently, end action " + end + ", scroll " + strip.getScrollX());
                touchCurrency(strip, down, end, "JPY");
                if (end == MotionEvent.ACTION_CANCEL)
                    require(changes.isEmpty() && text(strip, "CNY").isSelected() &&
                            text(strip, "CNY").getCurrentTextColor() == style.primary, "cancelled currency drag changed selection");
            }
            require(changes.equals(Arrays.asList("JPY")) && text(strip, "JPY").isSelected(),
                    "currency drag must commit only its final destination once");
            require(text(strip, "USD").performClick() && changes.equals(Arrays.asList("JPY", "USD")),
                    "cash currency click failed after a drag");
        }
    }

    private static void touchCurrency(ViewGroup strip, long down, int action, String code) {
        TextView tab = text(strip, code);
        Rect bounds = new Rect();
        tab.getDrawingRect(bounds);
        strip.offsetDescendantRectToMyCoords(tab, bounds);
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0);
        try { strip.dispatchTouchEvent(event); }
        finally { event.recycle(); }
    }

    private static void checkCashBalanceGroups(ViewGroup card, String currency, String teamAmount,
                                               String localAmount, String teammateAmount,
                                               String teammateDeposits) {
        TextView tab = text(card, currency);
        require(tab != null && tab.performClick(), "cash balance currency tab missing: " + currency);
        TextView total = text(card, "全队总计"), local = text(card, "骑手甲（我）"), teammate = text(card, "骑手乙");
        require(total != null && local != null && teammate != null, "cash balance groups are missing");
        ViewGroup rows = (ViewGroup) total.getParent();
        while (rows != card && text(rows, "骑手乙") == null) rows = (ViewGroup) rows.getParent();
        View totalRow = memberBlock(rows, total);
        View localRow = memberBlock(rows, local), teammateRow = memberBlock(rows, teammate);
        require(localRow.getParent() == rows && teammateRow.getParent() == rows &&
                        rows.indexOfChild(totalRow) < rows.indexOfChild(localRow) && rows.indexOfChild(localRow) < rows.indexOfChild(teammateRow),
                "cash total and members did not appear in order for " + currency);
        require(!containsText(rows, "%") && !containsText(rows, "已用") && !containsText(rows, "入账"),
                "cash rows still show percentages or redundant labels");
        // Only the companion adds opening cash and a top-up in this fixture.
        checkCashRow(totalRow, currency, teamAmount, teammateDeposits);
        checkCashRow(localRow, currency, localAmount, "0.00");
        checkCashRow(teammateRow, currency, teammateAmount, teammateDeposits);
    }

    private static void checkCashRow(View row, String currency, String amount, String deposits) {
        require(containsText(row, amount + " " + currency) && countViews(row, LedgerCharts.RatioBar.class) == 1,
                "signed cash or remaining balance track missing for " + amount + " " + currency);
        TextView figure = text(row, "0.00".equals(deposits) ? "—" : deposits);
        require(figure != null && ("累计流入 " + deposits + " " + currency).equals(figure.getContentDescription()),
                "cash deposits did not track the selected member or currency: " + deposits + " " + currency);
    }

    private static int countViews(View view, Class<? extends View> type) {
        int count = type.isInstance(view) ? 1 : 0;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) count += countViews(group.getChildAt(i), type);
        }
        return count;
    }

    private static View memberBlock(ViewGroup rows, View name) {
        View block = name;
        while (block.getParent() instanceof View && block.getParent() != rows)
            block = (View) block.getParent();
        require(block.getParent() == rows, "member row escaped its containing section");
        return block;
    }

    private static void checkCurrencyForms(Instrumentation instrumentation, Activity activity, LedgerStore store,
                                           LedgerStore.Trip trip) {
        Context context = instrumentation.getTargetContext();
        CurrencyHistory history = new CurrencyHistory(context.getSharedPreferences("ui", 0), store);
        history.remember(trip.id, "EUR", "CNY");
        require(history.options(trip.id, "CNY").equals(Arrays.asList("EUR", "USD")),
                "local and synchronized currencies were not combined");
        history.remove(trip.id, "USD");
        require(!history.options(trip.id, "CNY").contains("USD"), "removed synchronized currency came back");
        history.remember(trip.id, "USD", "EUR");
        require(history.options(trip.id, "CNY").contains("USD"), "explicit reuse did not restore the currency");

        instrumentation.runOnMainSync(() -> {
            text(activity.getWindow().getDecorView(), "记账").performClick();
            amount(activity.getWindow().getDecorView()).setText("7.77");
        });
        instrumentation.waitForIdleSync();
        instrumentation.runOnMainSync(() -> {
            View root = activity.getWindow().getDecorView();
            if (!text(root, "记账").isShown()) activity.onBackPressed();
        });
        instrumentation.waitForIdleSync();
        instrumentation.runOnMainSync(() -> {
            View root = activity.getWindow().getDecorView();
            View cash = text(root, "现金管理");
            ScrollView scroll = containingScroll(cash);
            scroll.scrollTo(0, scroll.getChildAt(0).getHeight());
            require(fullyVisible(cash) && fullyVisible(text(root, "入账")) &&
                    fullyVisible(text(root, "还款")) && fullyVisible(text(root, "换汇")) &&
                    fullyVisible(text(root, "记账")), "cash controls after scrolling: " + bounds(cash) + ", " +
                            bounds(text(root, "入账")) + ", " + bounds(text(root, "还款")) + ", " +
                            bounds(text(root, "换汇")) + ", navigation " + bounds(text(root, "记账")));
        });
        for (String action : new String[]{"入账", "还款", "换汇"}) {
            instrumentation.runOnMainSync(() -> {
                View button = description(activity.getWindow().getDecorView(), action);
                require(button != null && button.performClick(), "missing ledger action " + action);
            });
            instrumentation.waitForIdleSync();
            instrumentation.runOnMainSync(() -> {
                View dialog = windowWithText("保存");
                require(dialog != null, "form did not open for " + action);
                DisplayChecks.inputAlignment(dialog, null);
                String[] labels = "换汇".equals(action) ? new String[]{"换出货币", "换入货币"} : new String[]{"货币代码"};
                for (String label : labels) {
                    require(fullyVisible(labeledInput(dialog, label)) &&
                            fullyVisible(description(dialog, "选择曾用" + label)), "currency capsule clipped for " + label);
                }
                require(fullyVisible(text(dialog, "保存")), "save action clipped for " + action);
                if ("换汇".equals(action)) {
                    requireNext(labeledInput(dialog, "换出金额"), labeledInput(dialog, "换入金额"));
                    for (String prefix : new String[]{"换出", "换入"}) {
                        Rect value = new Rect(), code = new Rect();
                        labeledInput(dialog, prefix + "金额").getGlobalVisibleRect(value);
                        labeledInput(dialog, prefix + "货币").getGlobalVisibleRect(code);
                        require(value.right <= code.left && Math.abs(value.centerY() - code.centerY()) <= new LedgerStyle(activity).dp(4),
                                "amount and currency do not align");
                    }
                    require(description(dialog, "选择曾用换入货币").performClick(), "history was not clickable");
                } else {
                    requireNext(labeledInput(dialog, "还款".equals(action) ? "还款金额" : "金额"),
                            labeledInput(dialog, "货币代码"));
                    if ("入账".equals(action)) {
                        labeledInput(dialog, "金额").setText("2.50");
                        text(dialog, "保存").performClick();
                        View root = activity.getWindow().getDecorView();
                        require("7.77".contentEquals(amount(root).getText()) &&
                                fullyVisible(text(root, "现金管理")), "saving cash reset the quick entry draft or scroll position");
                    } else text(dialog, "取消").performClick();
                }
            });
            if ("入账".equals(action)) {
                java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
                long deadline = SystemClock.elapsedRealtime() + 5000;
                do {
                    instrumentation.runOnMainSync(() -> closed.set(windowWithText("持有人") == null));
                    if (!closed.get()) SystemClock.sleep(40);
                } while (!closed.get() && SystemClock.elapsedRealtime() < deadline);
                require(closed.get(), "cash save did not finish");
            }
        }
        long end = SystemClock.elapsedRealtime() + 4000;
        java.util.concurrent.atomic.AtomicBoolean selected = new java.util.concurrent.atomic.AtomicBoolean();
        do {
            instrumentation.runOnMainSync(() -> {
                View menu = windowWithText("×");
                if (menu != null && text(menu, "EUR") != null) selected.set(text(menu, "EUR").performClick());
            });
            if (!selected.get()) SystemClock.sleep(40);
        } while (!selected.get() && SystemClock.elapsedRealtime() < end);
        require(selected.get(), "exchange history did not offer the shared currency");
        instrumentation.runOnMainSync(() -> {
            View dialog = windowWithText("保存");
            require("EUR".contentEquals(labeledInput(dialog, "换入货币").getText()),
                    "selecting a history item did not fill the exchange field");
            EditText from = labeledInput(dialog, "换出金额");
            // This test constrains the viewport itself instead of relying on the host IME.
            from.setShowSoftInputOnFocus(false);
            labeledInput(dialog, "换入金额").setShowSoftInputOnFocus(false);
            ScrollView scroll = containingScroll(from);
            require(scroll != null, "exchange fields lack a scroll viewport");
            ViewGroup.LayoutParams params = scroll.getLayoutParams();
            params.height = Math.round(116 * scroll.getResources().getDisplayMetrics().density);
            scroll.setLayoutParams(params);
            require(from.requestFocus(), "first amount could not receive focus");
        });
        instrumentation.waitForIdleSync();
        instrumentation.runOnMainSync(() -> {
            View dialog = windowWithText("保存");
            require(!fullyVisible(labeledInput(dialog, "换入金额")), "small viewport did not exercise clipping");
            labeledInput(dialog, "换出金额").onEditorAction(EditorInfo.IME_ACTION_NEXT);
        });
        java.util.concurrent.atomic.AtomicBoolean nextVisible = new java.util.concurrent.atomic.AtomicBoolean();
        long scrollDeadline = SystemClock.elapsedRealtime() + 2000;
        do {
            instrumentation.runOnMainSync(() -> {
                EditText to = labeledInput(windowWithText("保存"), "换入金额");
                nextVisible.set(to.hasFocus() && fullyVisible(to) && containingScroll(to).getScrollY() > 0);
            });
            if (!nextVisible.get()) SystemClock.sleep(40);
        } while (!nextVisible.get() && SystemClock.elapsedRealtime() < scrollDeadline);
        instrumentation.runOnMainSync(() -> {
            View dialog = windowWithText("保存");
            EditText to = labeledInput(dialog, "换入金额");
            Rect visible = new Rect();
            to.getGlobalVisibleRect(visible);
            require(nextVisible.get(), "IME Next did not reveal the second amount (focused=" + to.hasFocus() +
                    ", bounds=" + visible.toShortString() + ", expected height=" + to.getHeight() +
                    ", scroll=" + containingScroll(to).getScrollY() + ")");
            require(fullyVisible(text(dialog, "保存")), "scrolling hid the save action");
            text(dialog, "取消").performClick();
        });
    }

    private static EditText labeledInput(View root, String label) {
        View direct = description(root, "备注（可选）".equals(label) ? "备注" : label);
        if (direct instanceof EditText) return (EditText) direct;
        java.util.ArrayList<View> labels = new java.util.ArrayList<>();
        root.findViewsWithText(labels, label, View.FIND_VIEWS_WITH_TEXT);
        for (View caption : labels) {
            if (caption instanceof TextView && label.contentEquals(((TextView) caption).getText()) &&
                    caption.getLabelFor() != View.NO_ID) {
                View field = root.findViewById(caption.getLabelFor());
                if (field instanceof EditText) return (EditText) field;
            }
        }
        throw new AssertionError("missing labeled input " + label);
    }

    private static void requireNext(EditText field, EditText next) {
        require(field.getImeOptions() == EditorInfo.IME_ACTION_NEXT && field.focusSearch(View.FOCUS_FORWARD) == next,
                "keyboard Next has the wrong destination");
    }

    private static ScrollView containingScroll(View view) {
        for (android.view.ViewParent parent = view.getParent(); parent != null; parent = parent.getParent())
            if (parent instanceof ScrollView) return (ScrollView) parent;
        return null;
    }

    private static View windowWithText(String label) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View window = windows.get(i);
            TextView match = text(window, label);
            if (match != null && match.isShown()) return window;
        }
        return null;
    }

    private static void waitForDialog(Instrumentation instrumentation, String anchor, java.util.function.Predicate<View> ready,
                                      String failure) {
        java.util.concurrent.atomic.AtomicBoolean shown = new java.util.concurrent.atomic.AtomicBoolean();
        long deadline = SystemClock.elapsedRealtime() + 5000;
        do {
            instrumentation.runOnMainSync(() -> {
                View dialog = windowWithText(anchor);
                shown.set(dialog != null && ready.test(dialog));
            });
            if (shown.get()) return;
            SystemClock.sleep(40);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(failure);
    }

    private static View description(View root, String expected) {
        java.util.ArrayList<View> matches = new java.util.ArrayList<>();
        root.findViewsWithText(matches, expected, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        for (View view : matches) if (expected.contentEquals(view.getContentDescription())) return view;
        return null;
    }

    private static boolean fullyVisible(View view) {
        Rect bounds = new Rect();
        // Global bounds round fractional device pixels outwards and can be one pixel larger.
        return view != null && view.getWidth() > 0 && view.getHeight() > 0 && view.getGlobalVisibleRect(bounds) &&
                bounds.width() >= view.getWidth() && bounds.height() >= view.getHeight();
    }

    private static String bounds(View view) {
        if (view == null) return "missing";
        Rect visible = new Rect();
        view.getGlobalVisibleRect(visible);
        return view.getWidth() + "x" + view.getHeight() + " visible " + visible.toShortString();
    }

    private static void waitForText(Instrumentation instrumentation, Activity activity, String label) {
        waitForText(instrumentation, activity, label, null);
    }

    // Sync can replace the entire ListView between two UI tasks. Inspect the same
    // attached view that satisfied the wait, after the new header has been laid out.
    private static void waitForText(Instrumentation instrumentation, Activity activity, String label,
                                    java.util.function.Consumer<View> inspect) {
        java.util.concurrent.atomic.AtomicBoolean visible = new java.util.concurrent.atomic.AtomicBoolean();
        long end = SystemClock.elapsedRealtime() + 5000;
        do {
            instrumentation.runOnMainSync(() -> {
                View root = activity.getWindow().getDecorView();
                TextView match = text(root, label);
                if (match == null) return;
                if (inspect != null) {
                    if (!match.isShown() || !match.isLaidOut()) return;
                    inspect.accept(root);
                }
                visible.set(true);
            });
            if (visible.get()) return;
            SystemClock.sleep(40);
        } while (SystemClock.elapsedRealtime() < end);
        throw new AssertionError("Review did not show " + label);
    }

    private static TeamTransportAdapter transport(Activity activity) throws Exception {
        Field field = MainActivity.class.getDeclaredField("teamTransport");
        field.setAccessible(true);
        return (TeamTransportAdapter) field.get(activity);
    }

    static void runTeamSetup(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        Activity page = instrumentation.startActivitySync(new Intent(context, TeamSetupActivity.class)
                .putExtra(TeamSetupActivity.MODE, TeamSetupActivity.CREATE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            instrumentation.runOnMainSync(() -> {
                View root = page.getWindow().getDecorView();
                require(text(root, "打开应用权限设置") == null, "the setup page still shows the permission shortcut");
                require(text(root, "生成邀请").performClick(), "create button missing");
                require(text(root, "请填写旅行名称（最多 80 字）") != null, "validation did not appear inline");
                requireNext(input(root, "旅行名称"), input(root, "本人名称"));
                DisplayChecks.inputAlignment(root, null);
                input(root, "旅行名称").setText("内联组队检查");
                input(root, "本人名称").setText("　");
                text(root, "生成邀请").performClick();
                require(text(root, "请填写本人名称") != null && input(root, "本人名称").hasFocus(),
                        "empty organizer name did not receive inline validation and focus");
                input(root, "本人名称").setText("组织者甲");
                require(text(root, "请填写本人名称") == null, "stale organizer error after correcting name");
                require(text(root, "小队人数") != null && input(root, "HTTPS 中转地址（选填）") == null,
                        "the create page kept the old controls");
                java.util.ArrayList<View> sliders = new java.util.ArrayList<>();
                root.findViewsWithText(sliders, "小队人数，1 人，包括你", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
                require(sliders.size() == 1 && sliders.get(0) instanceof SeekBar, "team size slider is missing");
                SeekBar count = (SeekBar) sliders.get(0);
                require(count.getMin() == 1 && count.getMax() == 5, "team size slider bounds are wrong");
                count.setProgress(2);
                require(text(root, "2 人") != null, "slider did not update the displayed count");
                require(text(root, "生成邀请").performClick(), "could not create an open team");
                root = page.getWindow().getDecorView();
                require(text(root, "已加入 1 / 2 人") != null && text(root, "组织者甲") != null,
                        "organizer membership count is not shown inline");
                require(text(root, "复制令牌") != null && !hasVisibleCode(root), "token should be behind its button");
                require(text(root, "小队人数") == null && text(root, "保存中转地址") == null,
                        "the invite page retained the count picker or relay action");
            });
        } finally {
            instrumentation.runOnMainSync(page::finish);
            require(setupTransport(page).nearby == null, "setup listener must be released before the exit transition");
            instrumentation.waitForIdleSync();
        }
        long end = SystemClock.elapsedRealtime() + 2500;
        while (!page.isDestroyed() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(50);
        require(setupTransport(page).nearby == null, "organizer kept listening after leaving setup");
        require("组织者甲".equals(LedgerStore.application(context).lastSelfName()),
                "successful team creation did not supply the next default");
    }

    static void runTeamJoin(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        PeerProtocolChecks.Ctx organizer = new PeerProtocolChecks.Ctx(context);
        try (LedgerStore remote = new LedgerStore(organizer); LedgerStore local = new LedgerStore(context)) {
            // Keep this check executable independently of runTeamSetup.
            if (local.lastSelfName().isEmpty() || local.lastSelfName().equals("组织者乙"))
                local.createOpenTeam("回填测试", "组织者甲", 1);
            String previous = local.lastSelfName();
            String conflict = remote.inviteCode(remote.createOpenTeam("同名测试", previous, 2));
            LedgerStore.Trip created = remote.createOpenTeam("同行测试", "组织者乙", 2);
            String code = remote.inviteCode(created);
            Activity page = instrumentation.startActivitySync(new Intent(context, TeamSetupActivity.class)
                    .putExtra(TeamSetupActivity.MODE, TeamSetupActivity.JOIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                instrumentation.runOnMainSync(() -> {
                    View root = page.getWindow().getDecorView();
                    require(text(root, "打开应用权限设置") == null, "the join page still shows the permission shortcut");
                    LedgerStyle style = new LedgerStyle(page);
                    require(style.onPrimary != style.primary && text(root, "扫码加入").getCurrentTextColor() == style.onPrimary &&
                            text(root, "相册选图").getCurrentTextColor() == style.primary,
                            "scan is not the primary action");
                    require(text(root, "读取令牌").getVisibility() == View.GONE, "backup token should start collapsed");
                    text(root, "令牌加入  ▾").performClick();
                    java.util.ArrayList<View> fields = new java.util.ArrayList<>();
                    root.findViewsWithText(fields, "备用令牌", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
                    EditText token = (EditText) fields.stream().filter(view -> view instanceof EditText).findFirst().get();
                    require(token.getHint() == null && token.isShown(), "expanded token field should be visible and have no hint");
                    DisplayChecks.inputAlignment(root, null);
                    token.setText(conflict);
                    text(root, "读取令牌").performClick();
                    require(input(root, "本人名称").length() == 0, "prefill collided with the organizer");
                    token.setText(code.substring(0, 3) + " \n" + code.substring(3));
                    text(root, "读取令牌").performClick();
                    require(text(root, "同行测试") != null && text(root, "2 人小队") != null,
                            "join details not shown inline");
                    require(previous.contentEquals(input(root, "本人名称").getText()), "missing local name on join");
                    DisplayChecks.inputAlignment(root, null);
                    input(root, "本人名称").setText("");
                    text(root, "确认加入").performClick();
                    require(text(root, "请填写本人名称") != null && input(root, "本人名称").hasFocus(),
                            "missing empty name validation");
                    input(root, "本人名称").setText("组织者乙");
                    require(text(root, "请填写本人名称") == null, "stale error after editing name");
                    require(text(root, "该名称已在其他设备登记") != null, "known name collision was not shown before submit");
                    input(root, "本人名称").setText("自由命名");
                    text(root, "确认加入").performClick();
                    require(text(page.getWindow().getDecorView(), "正在加入…") != null, "connecting state missing");
                });
                Field start = TeamSetupActivity.class.getDeclaredField("startedAt");
                start.setAccessible(true);
                instrumentation.runOnMainSync(() -> {
                    try { start.setLong(page, SystemClock.elapsedRealtime() - TeamJoiner.WAIT_MILLIS - 1); }
                    catch (IllegalAccessException error) { throw new AssertionError(error); }
                });
                SystemClock.sleep(450);
                instrumentation.runOnMainSync(() -> {
                    View root = page.getWindow().getDecorView();
                    require(text(root, "连接超时，请队友打开邀请页后重试") != null,
                            "join timeout did not give an inline explanation");
                    try { require(setupTransport(page).nearby == null, "join timeout kept radios running"); }
                    catch (ReflectiveOperationException error) { throw new AssertionError(error); }
                    require(text(root, "重试连接").performClick(), "join retry was not available");
                });
                require(previous.equals(local.lastSelfName()), "an unconfirmed join replaced the default");
                Team.Identity guest = Team.Identity.load(context);
                JSONObject grant = remote.enroll(created, Team.Identity.load(organizer), guest.deviceId, guest.key, "", "自由命名");
                local.acceptSeat(local.getTrip(created.id), grant, guest.deviceId, guest.key, grant.getString("member"));
                // This fixture commits the grant directly. Notify the coordinator just as
                // the protocol's enrollment callback does after a real exchange.
                PeerSync joined = setupTransport(page).nearby;
                require(joined != null, "retry did not restart nearby enrollment");
                joined.syncNow();
                waitForText(instrumentation, page, "已加入小队");
                require(!page.isFinishing(), "success not visible before return");
                long end = SystemClock.elapsedRealtime() + 4000;
                while (!page.isFinishing() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(100);
                require(page.isFinishing(), "join page did not return after success");
            } finally { instrumentation.runOnMainSync(page::finish); instrumentation.waitForIdleSync(); }
            Activity next = instrumentation.startActivitySync(new Intent(context, TeamSetupActivity.class)
                    .putExtra(TeamSetupActivity.MODE, TeamSetupActivity.CREATE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                instrumentation.runOnMainSync(() -> {
                    EditText self = input(next.getWindow().getDecorView(), "本人名称");
                    require("自由命名".contentEquals(self.getText()), "new trip did not prefill the latest joined name");
                    self.setText("未提交");
                });
            } finally { instrumentation.runOnMainSync(next::finish); instrumentation.waitForIdleSync(); }
            require("自由命名".equals(local.lastSelfName()), "abandoned form changed the default");
        } finally { organizer.cleanup(); }
    }

    static void runTeamFullAfterReinstall(Instrumentation instrumentation) throws Exception {
        Context context = instrumentation.getTargetContext();
        PeerProtocolChecks.Ctx organizer = new PeerProtocolChecks.Ctx(context);
        PeerProtocolChecks.Ctx originalInstall = new PeerProtocolChecks.Ctx(context);
        try (LedgerStore remote = new LedgerStore(organizer); LedgerStore currentInstall = new LedgerStore(context);
             ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            LedgerStore.Trip created = remote.createOpenTeam("重装后的两人旅行", "组织者甲", 2);
            Team.Identity issuer = Team.Identity.load(organizer);
            Team.Identity original = Team.Identity.load(originalInstall);
            remote.enroll(created, issuer, original.deviceId, original.key, "", "Eureka");
            new LedgerActions(remote).expense(created, created.localPerson, "CNY", "15", false, "旧账");
            LedgerStore.Trip pending = currentInstall.joinTrip(remote.inviteCode(created), "Eureka");

            java.util.concurrent.FutureTask<TeamProtocol.Admission.Reason> response = new java.util.concurrent.FutureTask<>(() -> {
                try (Socket client = listener.accept()) {
                    client.setSoTimeout(6000);
                    new TeamProtocol(remote, created, issuer, QUIET, () -> { }).accept(
                            new PeerWire(client.getInputStream(), client.getOutputStream(), () -> { }));
                    throw new AssertionError("a fresh installation took over the registered member");
                } catch (TeamProtocol.Admission denied) { return denied.reason; }
            });
            Thread server = new Thread(response, "full-team-join-fixture");
            server.setDaemon(true);
            server.start();

            Activity page = instrumentation.startActivitySync(new Intent(context, TeamSetupActivity.class)
                    .putExtra(TeamSetupActivity.MODE, TeamSetupActivity.JOIN).putExtra(TeamSetupActivity.TRIP, pending.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            try {
                PeerSync joining = setupTransport(page).nearby;
                require(joining != null, "the pending device did not start enrollment");
                String route = TeamProtocol.routeId(created.team, issuer.deviceId);
                joining.offer(new PeerRoutePolicy.Endpoint("wifi:full-team-test", PeerRoutePolicy.Channel.WIFI, route,
                        true, () -> openBadgeTestSocket(listener)));
                waitForText(instrumentation, page, "小队设备名额已满");
                require(response.get(3, java.util.concurrent.TimeUnit.SECONDS) == TeamProtocol.Admission.Reason.TEAM_FULL,
                        "the organizer did not reject the fresh installation as full");
                instrumentation.runOnMainSync(() -> {
                    View root = page.getWindow().getDecorView();
                    require(!text(root, "重试连接").isShown() && !text(root, "修改名称").isShown(),
                            "a full team still suggested retrying or renaming");
                    View anotherTrip = text(root, "另选旅行");
                    require(anotherTrip != null && anotherTrip.isShown() && anotherTrip.performClick(),
                            "no action to join a different trip");
                    require(text(page.getWindow().getDecorView(), "扫码加入") != null,
                            "the alternative action did not reopen the invite chooser");
                });
                require(currentInstall.getTrip(pending.id) != null && currentInstall.events(pending.id).isEmpty() &&
                                remote.seat(created.id, original.deviceId) != null && remote.events(created.id).size() == 1,
                        "leaving the blocked join altered the old seat or ledger");
            } finally { instrumentation.runOnMainSync(page::finish); instrumentation.waitForIdleSync(); }
        } finally { organizer.cleanup(); originalInstall.cleanup(); }
    }

    private static TeamTransportAdapter setupTransport(Activity activity) throws ReflectiveOperationException {
        Field field = TeamSetupActivity.class.getDeclaredField("transport");
        field.setAccessible(true);
        return (TeamTransportAdapter) field.get(activity);
    }

    private static EditText input(View view, String hint) {
        if (view instanceof EditText) {
            CharSequence currentHint = ((EditText) view).getHint();
            if (hint.equals(view.getContentDescription()) || (currentHint != null && hint.contentEquals(currentHint))) return (EditText) view;
        }
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
            EditText child = input(((ViewGroup) view).getChildAt(i), hint);
            if (child != null) return child;
        }
        return null;
    }

    private static boolean hasVisibleCode(View view) {
        if (view instanceof TextView && InviteQr.isTeamCode(((TextView) view).getText().toString())) return true;
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++)
            if (hasVisibleCode(((ViewGroup) view).getChildAt(i))) return true;
        return false;
    }

    private static void teamExchange(PeerSync sync, LedgerStore peerStore, LedgerStore.Trip peer, Context context) throws Exception {
        teamExchange(sync, peerStore, peer, context, PeerRoutePolicy.Channel.WIFI);
    }

    private static void teamExchange(PeerSync sync, LedgerStore peerStore, LedgerStore.Trip peer, Context context,
                                     PeerRoutePolicy.Channel channel) throws Exception {
        teamExchange(sync, peerStore, peer, context, channel, () -> { });
    }

    private static void teamExchange(PeerSync sync, LedgerStore peerStore, LedgerStore.Trip peer, Context context,
                                     PeerRoutePolicy.Channel channel, Runnable journalsCaptured) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             Socket client = new Socket("127.0.0.1", server.getLocalPort());
             Socket accepted = server.accept()) {
            client.setSoTimeout(8000);
            sync.accept(new PeerConnection(accepted.getInputStream(), accepted.getOutputStream(), accepted, null),
                    channel, "");
            TeamProtocol protocol = new TeamProtocol(peerStore, peer, Team.Identity.load(context), new PeerProtocol.Listener() {
                @Override public void authenticated(String id) { journalsCaptured.run(); }
                @Override public void stored(int count) { }
            }, () -> { });
            require(protocol.exchange(new PeerWire(client.getInputStream(), client.getOutputStream(), () -> { }), "").complete,
                    "group screen did not accept automatic exchange");
            // Let the coordinator consume the last receipt before this fixture closes its socket.
            require(client.getInputStream().read() == -1, "coordinator did not close the completed exchange");
        }
    }

    private static TextView text(View view, String expected) {
        if (view instanceof TextView && expected.contentEquals(((TextView) view).getText())) return (TextView) view;
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
            TextView result = text(((ViewGroup) view).getChildAt(i), expected); if (result != null) return result;
        }
        return null;
    }

    private static boolean containsText(View view, String expected) {
        if (view instanceof TextView && ((TextView) view).getText().toString().contains(expected)) return true;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) if (containsText(group.getChildAt(i), expected)) return true;
        }
        return false;
    }

    private static View recordContaining(View view, String expected) {
        if (view.getTag() instanceof LedgerReview.Row &&
                ((LedgerReview.Row) view.getTag()).label.contains(expected)) return view;
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
            View result = recordContaining(((ViewGroup) view).getChildAt(i), expected);
            if (result != null) return result;
        }
        return null;
    }

    private static void waitForRecordStatus(Instrumentation instrumentation, Activity activity, String label, boolean pending) {
        java.util.concurrent.atomic.AtomicBoolean matched = new java.util.concurrent.atomic.AtomicBoolean();
        long deadline = SystemClock.elapsedRealtime() + 5000;
        do {
            instrumentation.runOnMainSync(() -> {
                View root = activity.getWindow().getDecorView();
                TextView title = text(root, "全部记录");
                if (title != null && title.isShown()) root = (View) title.getParent().getParent();
                View record = recordContaining(root, label);
                if (record == null) return;
                View dot = record.findViewById(R.id.ledger_pending_dot);
                matched.set(dot != null && (dot.getVisibility() == View.VISIBLE) == pending &&
                        (!pending || (dot.isLaidOut() && dot.getTop() < record.getHeight() / 4 &&
                                dot.getLeft() > record.getWidth() * 3 / 4)) &&
                        ((GradientDrawable) dot.getBackground()).getColor().getDefaultColor() == new LedgerStyle(activity).pendingDot &&
                        record.getContentDescription().toString().endsWith("，待同步") == pending);
            });
            if (matched.get()) return;
            SystemClock.sleep(40);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("record status dot did not match pending=" + pending + " for " + label);
    }
    private static EditText amount(View view) {
        if (view instanceof EditText && "0.00".contentEquals(((EditText) view).getHint())) return (EditText) view;
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
            EditText result = amount(((ViewGroup) view).getChildAt(i)); if (result != null) return result;
        }
        return null;
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
