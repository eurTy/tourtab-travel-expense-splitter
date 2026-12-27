package com.rideledger;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.View;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class TeamSetupActivity extends LedgerActivity {
    static final String MODE = "mode", TRIP = "trip";
    static final String CREATE = "create", JOIN = "join", INVITE = "invite";
    private static final int SCAN = 1, IMAGE = 2, CAMERA_PERMISSION = 3;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService decoder = Executors.newSingleThreadExecutor();
    // Transport callbacks refresh membership immediately. Only user-visible deadlines
    // need a timer; an idle invitation page must not read SQLite four times per second.
    private final Runnable tick = this::refresh;
    private LedgerStyle style;
    private LedgerStore store;
    private TeamCreator creator;
    private TeamJoiner joiner;
    private TeamTransportAdapter transport;
    private String mode, tripId, invitation;
    private TeamProtocol.Admission joinFailure;
    private long startedAt, joinedAt;
    private boolean started;
    private LinearLayout body, identity, invitationPanel;
    private String displayedInvite;
    private TextView status, count, roster, history, nameConflict, joinHelp;
    private EditText title, name, manual;
    private Button tokenToggle, readToken;
    private boolean tokenExpanded;
    private SeekBar expected;
    private CompanionPicker companions;
    private RadioGroup seat;
    private AlertDialog textInviteDialog;
    private Button ready, retry, changeName, otherTrip;
    private LedgerStore.Trip preview;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        style = new LedgerStyle(this);
        store = LedgerStore.application(this);
        creator = new TeamCreator(store);
        joiner = new TeamJoiner(store);
        transport = new TeamTransportAdapter(this, store, added -> refresh(), true);
        mode = saved == null ? getIntent().getStringExtra(MODE) : saved.getString(MODE);
        tripId = saved == null ? getIntent().getStringExtra(TRIP) : saved.getString(TRIP);
        invitation = saved == null ? null : saved.getString("invite");
        tokenExpanded = saved != null && saved.getBoolean("tokenExpanded");
        long now = SystemClock.elapsedRealtime();
        startedAt = saved == null ? now : Math.min(now, saved.getLong("startedAt", now));
        joinedAt = saved == null ? 0 : saved.getLong("joinedAt");
        String rejection = saved == null ? "" : saved.getString("joinFailure", "");
        if (!rejection.isEmpty()) joinFailure = TeamProtocol.Admission.reported(saved.getString("joinFailureCode", ""), rejection);
        show();
        if (CREATE.equals(mode) && tripId != null) selectResult();
        if (saved != null) {
            if (title != null && saved.containsKey("title")) title.setText(saved.getString("title"));
            if (name != null && saved.containsKey("name")) name.setText(saved.getString("name"));
            if (manual != null && saved.containsKey("manual")) manual.setText(saved.getString("manual"));
            if (expected != null) expected.setProgress(saved.getInt("expected") + 1);
            if (companions != null) companions.restoreSelection(saved);
            if (seat != null) check(seat, saved.getInt("seat", -1));
        }
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString(MODE, mode);
        out.putString(TRIP, tripId);
        out.putString("invite", invitation);
        out.putBoolean("tokenExpanded", tokenExpanded);
        out.putLong("startedAt", startedAt);
        out.putLong("joinedAt", joinedAt);
        if (joinFailure != null) {
            out.putString("joinFailure", joinFailure.getMessage());
            out.putString("joinFailureCode", joinFailure.reason.name());
        }
        if (title != null) out.putString("title", value(title));
        if (name != null) out.putString("name", value(name));
        if (manual != null) out.putString("manual", value(manual));
        if (expected != null) out.putInt("expected", expected.getProgress() - 1);
        if (companions != null) companions.saveSelection(out);
        if (seat != null) out.putInt("seat", selected(seat));
    }

    @Override protected void onStart() {
        super.onStart();
        SyncBackground.foregroundEntered(this);
        started = true;
        LedgerStore.Trip current = trip();
        if (store.seatReleased(current)) {
            refresh();
            return;
        }
        if (!JOIN.equals(mode) || current == null || store.teamReady(current) ||
                (joinFailure == null && SystemClock.elapsedRealtime() - startedAt < TeamJoiner.WAIT_MILLIS))
            transport.select(current);
        main.post(tick);
    }

    private void releaseSetup() {
        started = false;
        main.removeCallbacks(tick);
        if (transport != null) transport.stop();
    }

    @Override public void finish() {
        super.finish();
        // The returning ledger may need the same listener before the exit animation ends.
        if (isFinishing()) releaseSetup();
    }

    @Override protected void onStop() {
        releaseSetup();
        SyncBackground.foregroundLeft(this);
        super.onStop();
    }

    @Override protected void onDestroy() {
        releaseSetup();
        if (textInviteDialog != null) textInviteDialog.dismiss();
        decoder.shutdownNow();
        if (companions != null) companions.dismiss();
        super.onDestroy();
    }

    private LedgerStore.Trip trip() { return tripId == null ? null : store.getTrip(tripId); }

    private void show() {
        if (companions != null) companions.dismiss();
        companions = null;
        title = name = manual = null;
        expected = null;
        seat = null;
        identity = null;
        invitationPanel = null;
        displayedInvite = null;
        count = roster = history = nameConflict = joinHelp = null;
        ready = retry = changeName = otherTrip = null;
        LedgerStore.Trip current = trip();
        String heading = JOIN.equals(mode) ? "加入小队" : current == null ? "新建旅行" : "邀请同伴";
        ScrollView scroll = new ScrollView(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int inset = style.contentInset(MeasureSpec.getSize(widthSpec), LedgerStyle.PAGE_INSET,
                        LedgerStyle.FORM_MAX_WIDTH);
                View body = getChildAt(0);
                if (body != null && body.getPaddingStart() != inset)
                    body.setPaddingRelative(inset, body.getPaddingTop(), inset, body.getPaddingBottom());
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        scroll.setFillViewport(true);
        // Insets may resize the viewport after the input was focused. Include its inline message.
        scroll.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (b - t != ob - ot) revealNameError();
        });
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setClipToPadding(false);
        int pageInset = dp(LedgerStyle.PAGE_INSET);
        content.setPadding(pageInset, dp(LedgerStyle.CONTROL_GAP), pageInset, dp(24));
        scroll.addView(content);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setFocusableInTouchMode(true);
        style.panel(body, LedgerStyle.CARD_RADIUS);
        int cardInset = dp(LedgerStyle.CARD_INSET);
        body.setPadding(cardInset, cardInset, cardInset, cardInset);
        content.addView(body, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(secondaryBackdrop(style));
        root.addView(style.topBar(heading, this::finish));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        FormInput.fitActivityWindow(getWindow(), root);
        setContentView(root);
        if (JOIN.equals(mode)) joining(current);
        else organizing(current);
        body.requestFocus();
        refresh();
    }

    private void organizing(LedgerStore.Trip current) {
        CompanionProfiles profiles = new CompanionProfiles(this, store);
        if (current == null) {
            title = input(body, "旅行名称", 80);
            addSelfName(body, null);
            FormInput.next(title, name);
            showTeamSize();
            companions = new CompanionPicker(this, style, profiles, title, expected);
            body.addView(companions, new LinearLayout.LayoutParams(-1, -2));
            status = text(body, "", LedgerStyle.LABEL, style.muted);
            clearStatusOnEdit(title);
            clearStatusOnEdit(name);
            button(body, "生成邀请", LedgerStyle.Action.PRIMARY, () -> {
                if (!value(title).isEmpty() && !validateSelfName(null)) return;
                try {
                    LedgerStore.Trip created = creator.create(value(title), value(name), expected.getProgress());
                    tripId = created.id;
                    startedAt = SystemClock.elapsedRealtime();
                    selectResult();
                    show();
                    transport.select(created);
                } catch (Exception error) { inline(error); }
            });
            return;
        }
        TextView tripTitle = style.sectionHeading(current.name);
        tripTitle.setMaxLines(2);
        tripTitle.setEllipsize(TextUtils.TruncateAt.END);
        count = style.text("", LedgerStyle.CAPTION, style.muted);
        style.statusMark(count, false);
        count.setVisibility(View.GONE);
        body.addView(style.fittingRow(tripTitle, count), new LinearLayout.LayoutParams(-1, -2));
        status = text(body, "", LedgerStyle.LABEL, style.muted);
        roster = text(body, "", LedgerStyle.BODY, style.ink);
        roster.setLineSpacing(dp(LedgerStyle.ITEM_GAP), 1f);
        if (current.people() > 1) {
            invitationPanel = new LinearLayout(this);
            invitationPanel.setOrientation(LinearLayout.VERTICAL);
            body.addView(invitationPanel, new LinearLayout.LayoutParams(-1, -2));
        }
        ready = button(body, "开始记账", LedgerStyle.Action.PRIMARY, () -> { selectResult(); finish(); });
        List<CompanionProfiles.Profile> peers = profiles.list(false);
        if (!peers.isEmpty()) {
            TextView summary = text(body, "历史同伴 · " + peers.size() + " 位", LedgerStyle.LABEL, style.muted);
            summary.setTypeface(LedgerStyle.MEDIUM);
            summary.setPadding(0, dp(16), 0, 0);
            List<String> names = new ArrayList<>();
            for (CompanionProfiles.Profile peer : peers) names.add(peer.name);
            TextView people = text(body, String.join("、", names), LedgerStyle.CAPTION, style.ink);
            people.setMaxLines(2);
            people.setEllipsize(TextUtils.TruncateAt.END);
            button(body, "再次组队", LedgerStyle.Action.OUTLINE, () -> {
                transport.stop();
                mode = CREATE;
                tripId = null;
                show();
            });
        }
    }

    private void updateInvitation(LedgerStore.Trip current) {
        if (invitationPanel == null) return;
        String code;
        try { code = current.people() > 1 ? creator.invite(current) : ""; }
        catch (Exception error) {
            if (textInviteDialog != null) textInviteDialog.dismiss();
            displayedInvite = null;
            invitationPanel.removeAllViews();
            text(invitationPanel, "邀请生成失败，请核对旅行信息", LedgerStyle.LABEL, style.warning);
            return;
        }
        if (code.equals(displayedInvite)) return;
        if (textInviteDialog != null) textInviteDialog.dismiss();
        displayedInvite = code;
        invitationPanel.removeAllViews();
        if (code.isEmpty()) return;
        int limit = dp(248);
        ImageView qr = new ImageView(this) {
            private int renderedSide;

            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                // Size the box independently of the bitmap, including on the first layout.
                int width = resolveSize(limit, widthSpec);
                setMeasuredDimension(width, resolveSize(Math.min(width, limit), heightSpec));
            }

            @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
                super.onSizeChanged(w, h, oldW, oldH);
                int side = Math.min(w, h);
                if (side <= 0 || side == renderedSide) return;
                renderedSide = side;
                try {
                    // Let the encoder choose integer-sized modules and retain its full quiet zone.
                    Bitmap bitmap = InviteQr.image(code, side);
                    bitmap.setDensity(Bitmap.DENSITY_NONE);
                    setImageBitmap(bitmap);
                    getDrawable().setFilterBitmap(false);
                } catch (Exception error) {
                    setVisibility(GONE);
                    LedgerStyle.notice(TeamSetupActivity.this, "二维码生成失败，请使用令牌");
                }
            }
        };
        qr.setContentDescription("小队邀请二维码");
        qr.setScaleType(ImageView.ScaleType.CENTER);
        LinearLayout.LayoutParams codeSize = new LinearLayout.LayoutParams(-1, -2);
        codeSize.topMargin = codeSize.bottomMargin = dp(LedgerStyle.CONTROL_GAP);
        invitationPanel.addView(qr, codeSize);
        button(invitationPanel, "复制令牌", LedgerStyle.Action.OUTLINE, () -> showTextInvite(current));
    }

    private void showTextInvite(LedgerStore.Trip current) {
        String code;
        try { code = creator.invite(current); }
        catch (Exception error) { inline(error); return; }

        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        boolean copied = false;
        if (clipboard != null) try {
            ClipData clip = ClipData.newPlainText(getString(R.string.tourtab_brand) + " 邀请令牌", code);
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
            clipboard.setPrimaryClip(clip);
            copied = true;
        } catch (RuntimeException ignored) { }

        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(24), 0, dp(24), 0);
        text(content, copied ? "令牌已复制" : "长按复制令牌", LedgerStyle.LABEL, style.primary);
        TextView token = text(content, code, LedgerStyle.LABEL, style.ink);
        token.setTextIsSelectable(true);
        token.setBackground(style.glass(LedgerStyle.CONTROL_RADIUS));
        int inset = dp(12);
        token.setPadding(inset, inset, inset, inset);
        token.setLineSpacing(dp(2), 1f);
        scroll.addView(content);
        textInviteDialog = new AlertDialog.Builder(this).setTitle("令牌").setView(scroll)
                .setPositiveButton("关闭", null).show();
        style.alertActions(textInviteDialog, LedgerStyle.Action.OUTLINE);
    }

    private void joining(LedgerStore.Trip current) {
        if (current == null) {
            button(body, "扫码加入", LedgerStyle.Action.PRIMARY, this::openScanner);
            button(body, "相册选图", LedgerStyle.Action.OUTLINE, () -> {
                Intent pick = new Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
                        .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_LOCAL_ONLY, true);
                try { startActivityForResult(pick, IMAGE); }
                catch (ActivityNotFoundException ignored) { updateText(status, "相册不可用，请使用令牌"); }
            });
            tokenToggle = button(body, "令牌加入", LedgerStyle.Action.QUIET, () -> setTokenExpanded(!tokenExpanded));
            manual = new EditText(this);
            manual.setContentDescription("备用令牌");
            manual.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            manual.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            manual.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4096)});
            manual.setMaxLines(4);
            style.boxedInput(manual);
            body.addView(manual, new LinearLayout.LayoutParams(-1, -2));
            readToken = button(body, "读取令牌", LedgerStyle.Action.OUTLINE, () -> readInvite(value(manual)));
            setTokenExpanded(tokenExpanded);
            identity = new LinearLayout(this);
            identity.setOrientation(LinearLayout.VERTICAL);
            body.addView(identity);
            status = text(body, "", LedgerStyle.LABEL, style.muted);
            clearStatusOnEdit(manual);
            if (invitation != null) readInvite(invitation);
        } else {
            tripLabels(body, current);
            text(body, "本人名称 · " + current.nameOf(current.localPerson), LedgerStyle.BODY, style.ink);
            status = text(body, "正在加入…", LedgerStyle.LABEL, style.muted);
            joinHelp = text(body, "", LedgerStyle.LABEL, style.muted);
            history = text(body, "", LedgerStyle.LABEL, style.muted);
            retry = button(body, "重试连接", LedgerStyle.Action.PRIMARY, () -> {
                startedAt = SystemClock.elapsedRealtime();
                joinFailure = null;
                transport.stop();
                transport.select(trip());
                refresh();
            });
            if (current.team.openSeats) changeName = button(body, "修改名称", LedgerStyle.Action.OUTLINE, () -> {
                // Pending devices cannot issue invites. Reuse the one the member actually scanned.
                chooseInvitation(invitation);
                if (name != null) name.setText(current.joinName);
            });
            otherTrip = button(body, "另选旅行", LedgerStyle.Action.PRIMARY, () -> chooseInvitation(null));
        }
    }

    private void chooseInvitation(String code) {
        transport.stop();
        joinFailure = null;
        tripId = null;
        invitation = code;
        preview = null;
        tokenExpanded = false;
        show();
    }

    private void readInvite(String code) {
        try {
            LedgerStore.Trip next = joiner.preview(code);
            String draft = name != null && preview != null && preview.team.fingerprint.equals(next.team.fingerprint)
                    ? name.getText().toString() : null;
            preview = next;
            invitation = code;
            identity.removeAllViews();
            tripLabels(identity, preview);
            name = null;
            nameConflict = null;
            seat = null;
            if (preview.team.openSeats) {
                addSelfName(identity, preview);
                if (draft != null) name.setText(draft);
                clearStatusOnEdit(name);
                addReservedNames(identity, preview);
            } else {
                text(identity, "请选择本人名称", LedgerStyle.LABEL, style.muted);
                seat = choices(identity, preview);
                seat.setOnCheckedChangeListener((group, id) -> updateText(status, ""));
            }
            button(identity, "确认加入", LedgerStyle.Action.PRIMARY, this::submitJoin);
            updateText(status, "");
        } catch (Exception error) {
            invitation = null;
            preview = null;
            identity.removeAllViews();
            inline(error);
        }
    }

    private void setTokenExpanded(boolean expanded) {
        tokenExpanded = expanded;
        tokenToggle.setText(expanded ? "令牌加入  ▴" : "令牌加入  ▾");
        tokenToggle.setContentDescription(expanded ? "收起备用令牌" : "展开备用令牌");
        manual.setVisibility(expanded ? View.VISIBLE : View.GONE);
        readToken.setVisibility(expanded ? View.VISIBLE : View.GONE);
    }

    private void submitJoin() {
        try {
            String member;
            if (name != null) {
                if (!validateSelfName(preview)) return;
                member = value(name);
            } else {
                int index = selected(seat);
                if (index < 0) throw new IllegalArgumentException("请选择本人名称");
                member = (String) seat.getChildAt(index).getTag();
            }
            LedgerStore.Trip current = joiner.join(invitation, member);
            tripId = current.id;
            startedAt = SystemClock.elapsedRealtime();
            joinedAt = 0;
            joinFailure = null;
            show();
            transport.select(current);
        } catch (Exception error) { inline(error); }
    }

    private void tripLabels(LinearLayout parent, LedgerStore.Trip current) {
        text(parent, current.name, LedgerStyle.SECTION_TITLE, style.title)
                .setTypeface(LedgerStyle.MEDIUM);
        text(parent, current.people() + " 人小队", LedgerStyle.LABEL, style.muted);
    }

    private void refresh() {
        main.removeCallbacks(tick);
        if (status == null || isFinishing()) return;
        LedgerStore.Trip current = trip();
        if (current == null) return;
        long now = SystemClock.elapsedRealtime();
        if (store.seatReleased(current)) {
            transport.stop();
            if (textInviteDialog != null) textInviteDialog.dismiss();
            body.removeAllViews();
            text(body, current.name, LedgerStyle.SECTION_TITLE, style.title);
            status = text(body, "席位已释放，请用新设备加入", LedgerStyle.BODY, style.muted);
            return;
        }
        if (JOIN.equals(mode)) {
            boolean enrolled = store.teamReady(current);
            TeamProtocol.Admission failure = transport.admissionFailure();
            if (failure != null) joinFailure = failure;
            boolean expired = now - startedAt >= TeamJoiner.WAIT_MILLIS;
            if (!enrolled && transport.nearby != null && (expired || joinFailure != null)) transport.stop();
            updateText(status, joiner.status(current, joinFailure == null ? "" : joinFailure.getMessage(), now - startedAt));
            boolean full = !enrolled && joinFailure != null && joinFailure.reason == TeamProtocol.Admission.Reason.TEAM_FULL;
            boolean originalRequired = joinFailure != null &&
                    joinFailure.reason == TeamProtocol.Admission.Reason.ORIGINAL_NAME_REQUIRED;
            boolean nameUsed = !enrolled && changeName != null && joinFailure != null &&
                    (originalRequired || joinFailure.reason == TeamProtocol.Admission.Reason.NAME_IN_USE);
            String help = full ? "换机或重装后，请队友释放席位，再用原名加入" :
                    nameUsed && !originalRequired ? "如有空位，可更名后以新成员身份加入" : "";
            updateText(joinHelp, help);
            joinHelp.setVisibility(help.isEmpty() ? View.GONE : View.VISIBLE);
            retry.setVisibility(!enrolled && !full && !nameUsed && (expired || joinFailure != null) ? View.VISIBLE : View.GONE);
            if (changeName != null) changeName.setVisibility(nameUsed && invitation != null ? View.VISIBLE : View.GONE);
            otherTrip.setText(nameUsed ? "重新加入" : "另选旅行");
            otherTrip.setVisibility(full || nameUsed ? View.VISIBLE : View.GONE);
            if (enrolled && joinedAt == 0) joinedAt = now;
            boolean receiving = enrolled && !transport.initialHistoryReceived() && transport.receivingInitialHistory() &&
                    now - joinedAt < TeamJoiner.HISTORY_WAIT_MILLIS;
            String historyLabel = !enrolled || transport.initialHistoryReceived() ? "" : receiving ?
                    "正在同步历史账目…" : "连接后自动补齐历史账目";
            updateText(history, historyLabel);
            history.setVisibility(historyLabel.isEmpty() ? View.GONE : View.VISIBLE);
            if (enrolled && started && !receiving && now - joinedAt >= TeamJoiner.RETURN_MILLIS) {
                selectResult();
                finish();
            } else if (!enrolled && !expired && joinFailure == null) {
                refreshAt(startedAt + TeamJoiner.WAIT_MILLIS);
            } else if (enrolled) {
                refreshAt(joinedAt + (receiving ? TeamJoiner.HISTORY_WAIT_MILLIS : TeamJoiner.RETURN_MILLIS));
            }
            return;
        }
        try {
            List<String> members = creator.roster(current);
            String total = "已加入 " + members.size() + " / " + current.people() + " 人";
            String names = String.join("\n", members);
            // A teammate may release a seat while this screen is open. Refresh its original
            // name in the code on roster changes without polling or redrawing unchanged QR data.
            if (!total.contentEquals(count.getText()) || !names.contentEquals(roster.getText()))
                updateInvitation(current);
            updateText(count, total);
            updateText(roster, names);
            boolean complete = members.size() == current.people();
            ready.setVisibility(complete ? View.VISIBLE : View.GONE);
            updateText(status, complete ? "小队已就绪" : now - startedAt >= TeamJoiner.WAIT_MILLIS ?
                    "可分享二维码或令牌" : "等待队友登记");
            if (!complete && now - startedAt < TeamJoiner.WAIT_MILLIS)
                refreshAt(startedAt + TeamJoiner.WAIT_MILLIS);
        } catch (Exception error) { inline(error); }
    }

    private void refreshAt(long deadline) {
        if (started && !isFinishing()) main.postDelayed(tick, Math.max(1, deadline - SystemClock.elapsedRealtime()));
    }

    private void openScanner() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startActivityForResult(new Intent(this, InviteScannerActivity.class), SCAN);
        } else {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != CAMERA_PERMISSION || isFinishing() || tripId != null) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openScanner();
        else updateText(status, "未授权相机，请从相册选图");
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || identity == null) return;
        if (request == SCAN) {
            String code = data.getStringExtra(InviteScannerActivity.EXTRA_INVITE);
            if (code != null) readInvite(code);
        } else if (request == IMAGE && data.getData() != null) {
            Uri image = data.getData();
            updateText(status, "识别中…");
            decoder.execute(() -> {
                String code = null;
                try { code = InviteQr.readImage(getContentResolver(), image); } catch (Exception ignored) { }
                String decoded = code;
                main.post(() -> {
                    if (isDestroyed() || isFinishing() || identity == null) return;
                    if (InviteQr.isTeamCode(decoded)) readInvite(decoded);
                    else updateText(status, "未识别到有效邀请二维码");
                });
            });
        }
    }

    private void selectResult() { setResult(RESULT_OK, new Intent().putExtra(TRIP, tripId)); }
    private void inline(Exception error) { updateText(status, error.getMessage() == null ? "操作失败，请重试" : error.getMessage()); }
    private String value(EditText field) { return field.getText().toString().trim(); }
    private int dp(int value) { return style.dp(value); }

    private Button button(LinearLayout parent, String label, LedgerStyle.Action role, Runnable action) {
        Button button = style.button(label, role, action);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.topMargin = dp(LedgerStyle.CONTROL_GAP);
        parent.addView(button, size);
        return button;
    }

    private TextView text(LinearLayout parent, String content, int size, int color) {
        TextView label = style.text(content, size, color);
        label.setPadding(0, dp(6), 0, dp(6));
        if (content.isEmpty()) label.setVisibility(View.GONE);
        parent.addView(label);
        return label;
    }

    private EditText input(LinearLayout parent, String label, int length) {
        TextView caption = text(parent, label, LedgerStyle.BODY, style.muted);
        caption.setTypeface(LedgerStyle.MEDIUM);
        EditText field = new EditText(this);
        field.setId(View.generateViewId());
        caption.setLabelFor(field.getId());
        field.setContentDescription(label);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(length)});
        field.setSingleLine(true);
        // Keep the keyboard's Next/Done actions while allowing long names to wrap on screen.
        field.setHorizontallyScrolling(false);
        field.setMaxLines(3);
        style.boxedInput(field);
        FormInput.done(field);
        parent.addView(field, new LinearLayout.LayoutParams(-1, -2));
        return field;
    }

    private void addSelfName(LinearLayout parent, LedgerStore.Trip invite) {
        name = input(parent, "本人名称", 30);
        String lastSelf = store.lastSelfName();
        // Taking over an existing identity must always be an explicit choice.
        if ((invite == null || !joiner.isReservedName(invite, lastSelf))
                && selfNameError(lastSelf, invite).isEmpty()) name.setText(lastSelf);
        nameConflict = text(parent, "", LedgerStyle.CAPTION, style.warning);
        nameConflict.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        nameConflict.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> revealNameError());
        TextView feedback = nameConflict;
        name.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (s.length() > 0 || feedback.length() > 0)
                    updateText(feedback, selfNameError(s.toString().trim(), invite));
            }
            @Override public void afterTextChanged(Editable s) { }
        });
    }

    private String selfNameError(String input, LedgerStore.Trip invite) {
        if (input.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c)
                || Character.getType(c) == Character.FORMAT)) return "请填写本人名称";
        try {
            Team.displayName(input);
        } catch (IllegalArgumentException invalid) {
            return "本人名称格式有误";
        }
        return invite == null ? "" : joiner.nameConflict(invite, input);
    }

    private boolean validateSelfName(LedgerStore.Trip invite) {
        String problem = selfNameError(value(name), invite);
        if (problem.isEmpty()) return true;
        updateText(status, "");
        updateText(nameConflict, problem);
        EditText field = name;
        field.requestFocus();
        field.setSelection(field.length());
        field.post(() -> {
            if (field != name || !field.isAttachedToWindow() || nameConflict.getVisibility() != View.VISIBLE) return;
            field.requestFocus();
            revealNameError();
            FormInput.showSystemKeyboard(field);
        });
        return false;
    }

    private void revealNameError() {
        if (name == null || !name.hasFocus() || nameConflict == null || nameConflict.getVisibility() != View.VISIBLE) return;
        name.requestRectangleOnScreen(new Rect(0, 0, name.getWidth(),
                name.getHeight() + nameConflict.getHeight() + dp(LedgerStyle.ITEM_GAP)), true);
    }

    private void clearStatusOnEdit(EditText field) {
        TextView feedback = status;
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (feedback.length() != 0) updateText(feedback, "");
            }
            @Override public void afterTextChanged(Editable s) { }
        });
    }

    private void updateText(TextView view, String text) {
        if (!text.contentEquals(view.getText())) view.setText(text);
        view.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void addReservedNames(LinearLayout parent, LedgerStore.Trip invite) {
        if (invite.seatNames.isEmpty()) return;
        text(parent, "待接管席位", LedgerStyle.LABEL, style.muted);
        EditText field = name;
        for (int i = 0; i < invite.people(); i++) {
            String original = invite.seatNames.get(invite.member(i));
            if (original == null || original.isEmpty()) continue;
            Button fill = button(parent, original, LedgerStyle.Action.TINT, () -> {
                field.setText(original);
                field.setSelection(field.length());
            });
            fill.setContentDescription("填入原名，" + original);
            fill.setSingleLine(false);
            fill.setTextSize(LedgerStyle.LABEL);
        }
    }

    private RadioGroup choices(LinearLayout parent, LedgerStore.Trip invite) {
        RadioGroup group = new RadioGroup(this);
        group.setOrientation(LinearLayout.VERTICAL);
        ColorStateList selection = new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[0]},
                new int[]{style.primary, style.muted});
        for (int i = 0; i < invite.people(); i++) {
            String member = invite.member(i);
            if (member.equals(invite.team.member(0)) && !invite.seatNames.containsKey(member)) continue;
            RadioButton button = new RadioButton(this);
            button.setId(View.generateViewId());
            button.setTag(member);
            button.setText(invite.nameOf(member));
            button.setSingleLine(false);
            button.setTextSize(LedgerStyle.BODY);
            button.setTextColor(style.ink);
            button.setButtonTintList(selection);
            button.setMinHeight(dp(LedgerStyle.CONTROL_HEIGHT));
            button.setBackground(style.ripple(null, LedgerStyle.CONTROL_RADIUS));
            group.addView(button, new RadioGroup.LayoutParams(-1, -2));
        }
        parent.addView(group, new LinearLayout.LayoutParams(-1, -2));
        return group;
    }

    private void showTeamSize() {
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        body.addView(header, new LinearLayout.LayoutParams(-1, -2));
        header.setPadding(0, dp(10), 0, 0);
        TextView label = text(header, "小队人数", LedgerStyle.BODY, style.muted);
        label.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_ledger_seats, 0, 0, 0);
        label.setCompoundDrawablePadding(dp(LedgerStyle.CONTROL_GAP));
        label.setTypeface(LedgerStyle.MEDIUM);
        label.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        TextView value = text(header, "1 人", LedgerStyle.LABEL, style.primary);
        style.statusMark(value, false);
        value.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

        expected = new SeekBar(this);
        expected.setMin(1);
        expected.setMax(Team.MAX_DEVICES);
        expected.setProgress(1);
        expected.setContentDescription("小队人数，1 人，包括你");
        expected.setThumbTintList(ColorStateList.valueOf(style.primary));
        expected.setProgressTintList(ColorStateList.valueOf(style.primary));
        GradientDrawable tick = new GradientDrawable();
        tick.setShape(GradientDrawable.OVAL);
        tick.setSize(dp(5), dp(5));
        tick.setColor(style.fieldLine);
        expected.setTickMark(tick);
        expected.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar slider, int people, boolean fromUser) {
                value.setText(people + " 人");
                slider.setContentDescription("小队人数，" + people + " 人，包括你");
                if (fromUser && companions != null) companions.limitSelection(people - 1);
            }
            @Override public void onStartTrackingTouch(SeekBar slider) { }
            @Override public void onStopTrackingTouch(SeekBar slider) { }
        });
        body.addView(expected, new LinearLayout.LayoutParams(-1, dp(48)));
    }

    private int selected(RadioGroup group) { return group.indexOfChild(group.findViewById(group.getCheckedRadioButtonId())); }
    private void check(RadioGroup group, int index) {
        if (index >= 0 && index < group.getChildCount()) group.check(group.getChildAt(index).getId());
    }
}
