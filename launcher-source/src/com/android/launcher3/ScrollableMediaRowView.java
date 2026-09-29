/*
 * Copyright (C) 2026 The trebufork Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.launcher3;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AnimationUtils;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.android.launcher3.statemanager.StateManager;

import java.util.List;

/**
 * trebufork: the built-in media player row of the scrollable home — the carousel of the
 * SystemUI shade/lockscreen media controls (MediaScrollView + MediaCarouselScrollHandler,
 * lineage-23.2) hosting ONE REAL PLAYER CARD PER MEDIA SESSION
 * ({@link ScrollableMediaCardView}, the media_session_view.xml + MediaControlPanel port):
 * the cards slide as real views when the user swipes, with the shade's fling-to-page,
 * snap-to-nearest, rubber-band at the ends, rounded-corner clipping mid-swipe and the
 * animated page dots (the PageIndicator port) tracking the fractional position.
 */
public class ScrollableMediaRowView extends FrameLayout implements ScrollableResizableRow {

    // The card carousel (a HorizontalScrollView; the touch/fling/snap logic lives in
    // ScrollableMediaCarouselScrollHandler — the MediaCarouselScrollHandler port).
    private final ScrollableMediaScrollView mScrollView;
    private final LinearLayout mCardContent;
    private final ScrollableMediaPageIndicator mPageIndicator;
    private final TextView mEmptyStub;
    private final ScrollableMediaCarouselScrollHandler mScrollHandler;
    // trebufork: the "no active players" placeholder (scrollable_media_empty_stub). Shown
    // in place of the carousel when the session list is empty — the dead card space the
    // user reported is replaced by a compact strip; hidden while the user is away from
    // home (launcherVisible() == false) so the desktop they return to has no media row
    // content at all (see onMeasure / onLayout / updatePlaceholderVisibility).

    @Nullable
    private ScrollableMediaController mSource;
    // Cards currently in the carousel, parallel to the carousel sessions.
    private final java.util.List<ScrollableMediaCardView> mCards = new java.util.ArrayList<>();
    // The sessions backing the cards (by token), so reorders keep pages anchored.
    private final java.util.List<MediaSession.Token> mCardTokens = new java.util.ArrayList<>();
    // Index of the card currently shown (kept in sync with the scroll handler).
    private int mCarouselIndex;
    // The session token of the card the user is actually looking at (settled page):
    // rebuilds re-anchor the carousel to THIS card, never to an index, so a reorder can
    // never swap a different player in front of the user.
    @Nullable
    private MediaSession.Token mVisibleCardToken;
    // True while a rebuild is in progress, so listener callbacks don't recurse.
    private boolean mRebuilding;
    // trebufork: a card-SET change was deferred because a launcher TRANSITION is in
    // flight (an app-open/home/swipe animation moves the desktop); it is applied as soon
    // as the transition ends. Changes during recents / another app in the foreground are
    // NOT deferred: the desktop is not visible there, so cards update invisibly.
    private boolean mPendingRebuild;
    // trebufork: the height the row reported at its last non-transition measure. During a
    // launcher transition the row KEEPS this height (a relayout mid-animation would shift
    // the animating window); the new natural height is adopted right after it ends.
    private int mLastIdleHeight = -1;
    // trebufork: the user is actively resizing this row (ScrollableWidgetResizeFrame):
    // during the drag the transition pin must not swallow the live height changes.
    private boolean mLiveResize;
    // trebufork: in-flight height animation (grow/collapse at idle home). Every frame
    // onMeasure reports the animated height; the per-frame onSizeChanged delta
    // scroll-compensates the list synchronously, so the elements above the row glide
    // and the rows below never move — no one-frame jumps.
    @Nullable
    private ValueAnimator mHeightAnimator;
    // The height the row last REPORTED (animated or final). -1 until the first measure.
    private int mLastAnimatedHeight = -1;
    // The target of the RUNNING height animation, -1 when none. Guards against the
    // per-frame requestLayout re-entering onMeasure and RESTARTING the animation from
    // its start value every frame (that made every height change a 1-frame jump).
    private int mAnimatedTarget = -1;

    // User-configurable size, persisted in ScrollableDesktopStore (same fields as widget
    // rows): width relative to the list width, height relative to the natural height.
    // The width is capped below 1.0 so the card never slides under the alphabet index
    // strip on the right edge of the desktop.
    public static final float MAX_WIDTH_SCALE = 0.9f;
    private float mWidthScale = 1f;
    private float mHeightScale = 1f;
    private float mPositionX = 0f;
    // Last measured card width (contentWidth), for the explicit card sizing above.
    private int mLastContentWidth;

    public ScrollableMediaRowView(Context context) {
        this(context, null);
    }

    public ScrollableMediaRowView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public ScrollableMediaRowView(Context context, @Nullable AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);

        inflate(getContext(), R.layout.scrollable_media_carousel_row, this);
        mScrollView = findViewById(R.id.scrollable_media_carousel_scroll);
        mCardContent = findViewById(R.id.scrollable_media_carousel_content);
        mPageIndicator = findViewById(R.id.scrollable_media_page_indicator);
        mEmptyStub = findViewById(R.id.scrollable_media_empty_stub);
        mScrollHandler = new ScrollableMediaCarouselScrollHandler(mScrollView, mPageIndicator);
        // trebufork: re-measure after every completed launcher transition — covers paths
        // where window focus never left the launcher window (e.g. closing a player from
        // recents), so the row can grow/collapse once back at idle home.
        registerStableHeightTrigger();
        // trebufork: HorizontalScrollView runs its own onTouchEvent and never reaches the
        // framework long-press detection, so a long-click listener on it is unreachable from
        // a real touch. The scroll handler detects a stationary press in its touch pipeline
        // (which sees every event) and fires this action — a press held still on the card
        // body opens the remove/reorder menu, exactly like long-pressing a widget row.
        mScrollHandler.setOnLongPressAction(() -> {
            android.util.Log.d("TrebuforkMedia", "carousel long-press -> row menu");
            performLongClick();
        });
        // A page the user settled on (drag or fling) becomes the active session — the
        // SystemUI "swiped-to player stays visible" behavior (pinSession).
        mScrollHandler.setVisibleCardChangedListener(index -> {
            if (index != mCarouselIndex && index < mCardTokens.size() && mSource != null) {
                mCarouselIndex = index;
                mVisibleCardToken = mCardTokens.get(index);
                updateSeekbarListening();
                List<MediaController> sessions = mSource.getSessionList();
                for (MediaController session : sessions) {
                    if (session.getSessionToken().equals(mCardTokens.get(index))) {
                        // fromSwipe=true: the activation came from the user's own gesture,
                        // so the row must not reorder the pages (no exit/enter transition
                        // replayed over the swipe the user just made).
                        mSource.pinSession(session, true);
                        break;
                    }
                }
            }
        });
    }

    /** Binds the media source (the shared session monitor). Safe to call repeatedly. */
    public void setSource(@Nullable ScrollableMediaController source) {
        if (mSource == source) {
            return;
        }
        if (mSource != null) {
            mSource.removeListener(mSourceListener);
        }
        mSource = source;
        if (mSource != null) {
            mSource.addListener(mSourceListener);
        }
        rebuildCarousel();
    }

    private final ScrollableMediaController.Listener mSourceListener =
            new ScrollableMediaController.Listener() {
                @Override
                public void onActiveControllerChanged() {
                    post(ScrollableMediaRowView.this::rebuildCarouselWhenIdle);
                }

                @Override
                public void onSessionListChanged() {
                    // trebufork: the SESSION SET changed (a player appeared/died) even though
                    // the active one may not have — like the shade's carousel, which rebuilds
                    // on every media-data update. Rebuild (deferred while a transition runs,
                    // same as above).
                    post(ScrollableMediaRowView.this::rebuildCarouselWhenIdle);
                }

                @Override
                public void onMediaChanged() {
                    post(() -> {
                        // Metadata/playback changes do not alter the page set: rebind the
                        // card of the changed session only (a full rebuild would reset the
                        // scroll position mid-gesture).
                        MediaController active = mSource == null
                                ? null : mSource.getController();
                        for (ScrollableMediaCardView card : mCards) {
                            MediaController bound = card.getBoundController();
                            if (bound != null && bound.equals(active)) {
                                card.setController(mSource, active);
                            }
                        }
                    });
                }
            };

    /**
     * trebufork: rebuilding the carousel (a new session's card appearing) changes the row's
     * measured height, which relayouts the whole desktop. When that happens while an app
     * launch animation is in flight (the app that just started a session), the relayout
     * shifts the animating window. So the rebuild is deferred until the launcher is back
     * in its NORMAL state, exactly what the shade does by not running the media transition
     * during an app launch.
     */
    private void rebuildCarouselWhenIdle() {
        rebuildCarouselWhenIdle(false);
    }

    private void rebuildCarouselWhenIdle(boolean reorderOnHomeReturn) {
        try {
            Launcher.getLauncher(getContext());
        } catch (ClassCastException | IllegalStateException e) {
            // No launcher context (preview): behave normally.
            rebuildCarousel(reorderOnHomeReturn);
            return;
        }
        // trebufork: only a rebuild that CHANGES THE CARD SET moves the row height (a new
        // card appears or an old one drops out). Such a rebuild must never run while the
        // user can see the row: a despawning player would vanish mid-gesture (an exit/enter
        // transition, a swipe or a height collapse in front of the user). Defer it to an
        // INVISIBLE moment — the launcher stopped or another app is in the foreground.
        // It is NEVER piggybacked onto the home return: the first frame back is exactly
        // when the user is looking, so a card dropped there would vanish in front of
        // them. The drain is safe while hidden: a stopped window's looper still runs
        // posts, only traversals stop, so the teardown happens without a single drawn
        // frame; whatever the drain misses settles on the next hidden moment. A pure
        // reorder (same cards, new order) keeps the height and is still applied right
        // away — in the background of the home transition.
        boolean setChangesPending = mSource == null
                ? !mCardTokens.isEmpty()
                : !hasSameCardSet(mSource.getSessionList());
        // trebufork: the deferral applies ONLY while a launcher TRANSITION is in flight
        // (an app-open/home/swipe animation moves the desktop — a card set change would
        // relayout it mid-animation). Recents and other apps in the foreground are NOT
        // transitions: the desktop is not visible there, so cards add/remove invisibly —
        // waiting for a moment that never comes left a zombie empty card on the desktop
        // (the empty player the user reported right after closing an app).
        boolean inTransition = false;
        try {
            inTransition = Launcher.getLauncher(getContext())
                    .getStateManager().isInTransition();
        } catch (ClassCastException | IllegalStateException ignored) {
            // No launcher context (preview): behave normally.
        }
        if (setChangesPending && inTransition) {
            mPendingRebuild = true;
            post(this::runPendingRebuildIfHidden);
            return;
        }
        mPendingRebuild = false;
        rebuildCarousel(reorderOnHomeReturn);
    }

    /**
     * trebufork: true when the row's window is effectively visible to the user (the window
     * is focused or the launcher activity is started). Same criterion as the background
     * height settle in onMeasure.
     */
    private boolean launcherVisible() {
        try {
            Launcher launcher = Launcher.getLauncher(getContext());
            return (launcher.getActivityFlags()
                    & com.android.launcher3.BaseActivity.ACTIVITY_STATE_WINDOW_FOCUSED) != 0
                    || launcher.isStarted();
        } catch (ClassCastException | IllegalStateException e) {
            // No launcher context (preview): treat as visible — never defer.
            return true;
        }
    }

    /**
     * trebufork: applies a deferred card-set change once the launcher is really hidden.
     * A stopped window's looper still runs posts, so this drain (scheduled on the deferral
     * itself and from the focus-lost passes, see onWindowFocusChanged) tears the card down
     * without a single drawn frame; whatever it misses stays deferred until the NEXT
     * hidden moment — the card simply outlives its session on screen, which is exactly
     * what the user asked for: the player never disappears in front of them.
     */
    private void runPendingRebuildIfHidden() {
        if (!mPendingRebuild || mRebuilding) {
            return;
        }
        // trebufork: drain as soon as the transition is over — the deferral is about
        // animations moving the desktop, not about the user "seeing" the row.
        boolean inTransition = false;
        try {
            inTransition = Launcher.getLauncher(getContext())
                    .getStateManager().isInTransition();
        } catch (ClassCastException | IllegalStateException ignored) {
        }
        if (inTransition) {
            postDelayed(this::runPendingRebuildIfHidden, 100);
            return;
        }
        mPendingRebuild = false;
        rebuildCarousel(false);
    }

    /** True when the live session set matches the built card set (order-insensitive). */
    private boolean hasSameCardSet(java.util.List<MediaController> sessions) {
        if (sessions == null || sessions.size() != mCardTokens.size()) {
            return false;
        }
        for (MediaController session : sessions) {
            if (!mCardTokens.contains(session.getSessionToken())) {
                return false;
            }
        }
        return true;
    }

    /** No-reorder rebuild (session events, playback changes, play/pause taps). */
    private void rebuildCarousel() {
        rebuildCarousel(false);
    }

    /** True when the session reports an actively-playing state. */
    private static boolean playing(MediaController session) {
        PlaybackState state = session == null ? null : session.getPlaybackState();
        return state != null
                && (state.getState() == PlaybackState.STATE_PLAYING
                || state.getState() == PlaybackState.STATE_BUFFERING
                || state.getState() == PlaybackState.STATE_FAST_FORWARDING
                || state.getState() == PlaybackState.STATE_REWINDING);
    }

    /**
     * trebufork: swaps the carousel and the "no active players" placeholder. An empty
     * session list (every card despawned — the rebuild deferred until an invisible moment
     * lands here) hides the carousel and shows the compact stub instead of the dead card
     * space; the placeholder itself is additionally hidden whenever the user is away from
     * the desktop (launcherVisible() == false), so returning home after quitting a player
     * in another app shows a clean desktop with no media row content at all.
     */
    private void updatePlaceholder(java.util.List<MediaController> sessions) {
        boolean empty = sessions == null || sessions.isEmpty();
        if (empty != (mEmptyStub.getVisibility() == VISIBLE)) {
            // The placeholder/card switch changes the row's natural height: the measure
            // below (and the scroll compensation in onSizeChanged) picks it up in the
            // same layout pass.
            requestLayout();
        }
        mEmptyStub.setVisibility(empty ? VISIBLE : GONE);
        mScrollView.setVisibility(empty ? GONE : VISIBLE);
        if (empty) {
            mPageIndicator.setNumPages(0);
        }
        updatePlaceholderVisibility();
    }

    /**
     * trebufork: when the user leaves the desktop while the placeholder is showing, the
     * stub hides with it (the user asked for exactly this); when they return to an empty
     * session list, the next rebuild shows it again. Called on focus changes and after
     * every visibility-affecting state change.
     */
    private void updatePlaceholderVisibility() {
        if (mEmptyStub.getVisibility() == VISIBLE && !launcherVisible()) {
            mEmptyStub.setVisibility(GONE);
            requestLayout();
        }
    }

    /**
     * Re-anchors the carousel to the card the user is looking at (by session token), or
     * to the active (playing) player on the home-return reorder. Never an index: an index
     * anchor after a reorder would show a DIFFERENT player than the user had on screen.
     */
    private void anchorCarousel(boolean toActivePlayer) {
        MediaController target = null;
        if (toActivePlayer) {
            target = mSource == null ? null : mSource.getController();
        }
        if (target == null) {
            ScrollableMediaCardView visible = findCard(mVisibleCardToken);
            if (visible != null && visible.getBoundController() != null) {
                target = visible.getBoundController();
            }
        }
        if (target != null) {
            int index = mCardTokens.indexOf(target.getSessionToken());
            if (index >= 0) {
                mCarouselIndex = index;
                mVisibleCardToken = target.getSessionToken();
                // trebufork: re-anchor UNCONDITIONALLY (not only when the index changed):
                // a snap cancelled by a rebuild/gesture race used to leave the carousel
                // parked BETWEEN pages at rest — the neighbor card then rendered past the
                // viewport. setVisibleMediaIndex forces scrollX to the exact page
                // boundary and defers internally when a gesture is in flight.
                mScrollHandler.setVisibleMediaIndex(index);
                return;
            }
        }
        if (mVisibleCardToken != null && !mCardTokens.contains(mVisibleCardToken)) {
            mVisibleCardToken = null;
        }
    }

    /**
     * Rebuilds the carousel page list from the shared monitor. Cards are keyed by session
     * token: sessions that stay keep their card (and the scroll position), removed ones
     * drop out, new ones get a card appended — exactly how the shade's
     * MediaCarouselController diffs the player set.
     */
    private void rebuildCarousel(boolean reorderOnHomeReturn) {
        if (mRebuilding) {
            return;
        }
        mRebuilding = true;
        try {
            List<MediaController> sessions = mSource == null
                    ? java.util.Collections.emptyList() : mSource.getSessionList();
            // trebufork: empty session list -> the "no active players" placeholder replaces
            // the whole carousel (the despawn drain lands here; see updatePlaceholder). The
            // row keeps its desktop slot for the long-press menu; the height collapses.
            updatePlaceholder(sessions);
            // trebufork: a rebuild with an UNCHANGED card set must not touch the carousel
            // at all: removeAllViews + re-add resets the scroll position, and the following
            // onPlayersChanged force-anchors scrollX — together they cancel a swipe that is
            // in flight (any playback-state change or media-notification update re-runs
            // this). Bail out early when the session set is identical.
            // trebufork: the carousel order follows the ACTIVE session first, the rest in
            // system order (getCarouselSessions / the shade's re-ranked player list): when
            // another app starts playing, its player moves to the FRONT — even while the
            // user is looking at the desktop. A pure reorder (same sessions, new order)
            // plays the metadata exit/enter transition instead of snapping (see below).
            java.util.List<ScrollableMediaCardView> newCards = new java.util.ArrayList<>();
            java.util.List<MediaSession.Token> newTokens = new java.util.ArrayList<>();
            MediaController activeSession = mSource == null ? null : mSource.getController();
            // Pass 1a: the active session's card first — ONLY when a reorder was armed by
            // returning to the desktop (passed as reorderOnHomeReturn) AND the active
            // session is actually PLAYING: the shade's sort key is (isPlaying && local,
            // …), so a paused player never jumps to the front on home return — pausing in
            // an app and swiping home must not reshuffle the pages. Otherwise the current
            // order is kept: swipes and play/pause taps never shuffle the pages.
            boolean reorder = reorderOnHomeReturn;
            if (activeSession != null && reorder) {
                if (playing(activeSession)) {
                    ScrollableMediaCardView card = findCard(activeSession.getSessionToken());
                    if (card != null) {
                        newCards.add(card);
                        newTokens.add(activeSession.getSessionToken());
                    }
                }
            }
            // Pass 1b: surviving cards KEEP THEIR CURRENT VISIBLE ORDER (not the system
            // order): a rebuild triggered by a play/pause tap or a notification update
            // must never silently reshuffle pages in front of the user. Only the
            // active-first pass (1a, armed by returning to the desktop) may reorder.
            // trebufork (like SystemUI's MediaCarouselController, which diffs the player
            // list against the authoritative mediaEntries map): a card may only survive
            // if its session is STILL in the controller's session list — otherwise a
            // duplicate that the controller already dropped (e.g. two sessions of one
            // app) would keep its card forever.
            java.util.Set<MediaSession.Token> liveTokens = new java.util.HashSet<>();
            for (MediaController session : sessions) {
                liveTokens.add(session.getSessionToken());
            }
            for (ScrollableMediaCardView existing : mCards) {
                MediaController bound = existing.getBoundController();
                MediaSession.Token token = bound == null ? null : bound.getSessionToken();
                boolean isActiveCard = activeSession != null && reorder
                        && token != null && token.equals(activeSession.getSessionToken());
                if (token == null || !liveTokens.contains(token) || newTokens.contains(token)) {
                    continue;
                }
                if (isActiveCard && playing(activeSession)) {
                    // The active card was placed by pass 1a when playing; it must not
                    // duplicate at its old position.
                    continue;
                }
                // Everything else survives in its current visible order. The active card
                // when PAUSED survives too: pass 1a only places a playing active card, so
                // dropping the paused active card here removed a player from the carousel
                // on every home-return rebuild (it vanished and reappeared on the next
                // rebuild — the player-count flapping when opening recents).
                newCards.add(existing);
                newTokens.add(token);
            }
            // Pass 2: brand-new sessions, appended.
            // trebufork: when a package's representative session SWAPPED (the dedupe
            // picked its playing session — e.g. pressing play in an mpv-based player),
            // the orphaned card is REBOUND to the new session instead of destroying and
            // recreating it: a fresh card would flash the white album placeholder (its
            // Monet scheme is extracted asynchronously) and replay the title enter
            // animation from blank, right in front of the user.
            java.util.List<ScrollableMediaCardView> orphans = new java.util.ArrayList<>();
            for (ScrollableMediaCardView card : mCards) {
                if (!newCards.contains(card)) {
                    orphans.add(card);
                }
            }
            // Set when a brand-new ACTIVE PLAYING session's card was inserted at the
            // front (below): the carousel must anchor onto it right away.
            boolean anchoredToNewActive = false;
            for (MediaController session : sessions) {
                if (findCard(session.getSessionToken()) == null
                        && !newTokens.contains(session.getSessionToken())) {
                    android.util.Log.d("TrebuforkMedia", "pass2 add "
                            + session.getPackageName());
                    ScrollableMediaCardView card = null;
                    for (java.util.Iterator<ScrollableMediaCardView> it =
                            orphans.iterator(); it.hasNext(); ) {
                        ScrollableMediaCardView orphan = it.next();
                        MediaController bound = orphan.getBoundController();
                        if (bound != null && bound.getPackageName()
                                .equals(session.getPackageName())) {
                            card = orphan;
                            it.remove();
                            break;
                        }
                    }
                    if (card == null) {
                        card = new ScrollableMediaCardView(getContext());
                    }
                    card.setController(mSource, session);
                    // trebufork: a brand-new session that is the ACTIVE one and actually
                    // PLAYING enters at the FRONT — the shade's TreeMap sorts a playing
                    // player first the moment it is added (e.g. leaving a PiP video into
                    // background playback while home is visible shows that player right
                    // away instead of appending it at the end). This visible insertion is
                    // the one exception to "reorder happens in the background".
                    if (activeSession != null && playing(activeSession)
                            && session.getSessionToken()
                                    .equals(activeSession.getSessionToken())) {
                        newCards.add(0, card);
                        newTokens.add(0, session.getSessionToken());
                        anchoredToNewActive = true;
                    } else {
                        newCards.add(card);
                        newTokens.add(session.getSessionToken());
                    }
                }
            }
            // Unregister cards that dropped out for real (their controller callbacks are
            // cleared inside the card when the binding changes).
            for (ScrollableMediaCardView card : orphans) {
                card.setController(null, null);
            }
            // trebufork: cheap no-set-change check BEFORE mutating anything: if the
            // surviving+appended token list equals the current one (same order, same
            // tokens), the child views are already correct — skip removeAllViews/re-add and
            // onPlayersChanged entirely so an in-flight swipe is never disturbed by a no-op
            // rebuild (any playback-state change or media-notification update re-runs this
            // through onActiveControllerChanged).
            boolean sameSet = newTokens.size() == mCardTokens.size();
            if (sameSet) {
                for (int i = 0; i < newTokens.size(); i++) {
                    if (!newTokens.get(i).equals(mCardTokens.get(i))) {
                        sameSet = false;
                        break;
                    }
                }
            }
            if (sameSet) {
                // trebufork: nothing to rebuild, but still re-anchor the scroll to the
                // visible page's exact boundary — repairs a carousel parked mid-page by an
                // earlier cancelled snap, without touching the child views.
                if (!newTokens.isEmpty()) {
                    anchorCarousel(false);
                }
                return;
            }
            // trebufork: cards were built — the carousel is back, hide the stub.
            updatePlaceholderVisibility();
            android.util.Log.d("TrebuforkMedia", "rebuild: cards=" + mCards.size()
                    + " reorder=" + reorder + " active="
                    + (activeSession == null ? "null" : activeSession.getPackageName())
                    + " activePlaying=" + playing(activeSession));
            StringBuilder dbg = new StringBuilder("carousel change:");
            for (MediaController c : sessions) {
                if (newTokens.contains(c.getSessionToken())) {
                    dbg.append(' ').append(c.getPackageName());
                }
            }
            dbg.append(" (src=");
            for (MediaController c : sessions) {
                dbg.append(c.getPackageName()).append(',');
            }
            dbg.append(") reorder=").append(reorder);
            android.util.Log.d("TrebuforkMedia", dbg.toString());
            // trebufork: a PURE REORDER (identical session set, different order) applies
            // silently: pages never shuffle while the user interacts — reordering only
            // happens on RETURNING TO THE DESKTOP (reorderOnHomeReturn, passed by window
            // focus / a completed launcher transition), and even then it is a quiet swap
            // without any exit/enter animation (the user asked for no slide animation).
            boolean pureReorder = newCards.size() == mCards.size()
                    && newCards.containsAll(mCards);
            int padding = getResources().getDimensionPixelSize(
                    R.dimen.scrollable_media_padding);
            if (pureReorder) {
                applyNewOrder(newCards, newTokens, padding);
                anchorCarousel(reorder);
                return;
            }
            mCards.clear();
            mCards.addAll(newCards);
            mCardTokens.clear();
            mCardTokens.addAll(newTokens);

            mCardContent.removeAllViews();
            for (int i = 0; i < mCards.size(); i++) {
                ScrollableMediaCardView card = mCards.get(i);
                // updateMediaPaddings: every card except the last carries the end margin
                // (qs_media_padding) that makes one page exactly one card width. The width
                // is set explicitly during onMeasure (below) — like the shade, where the
                // carousel measures each player at exactly its own width.
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        mLastContentWidth > 0 ? mLastContentWidth
                                : ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.rightMargin = i == mCards.size() - 1 ? 0 : padding;
                mCardContent.addView(card, lp);
            }

            mPageIndicator.setNumPages(mCards.size());
            if (mScrollHandler != null) {
                mScrollHandler.onPlayersChanged(
                        mScrollView.getWidth() > 0 ? mScrollView.getWidth() + padding : 0);
            }
            // Port of MediaCarouselController.updateSeekbarListening: only the page the
            // user is looking at extrapolates its progress; hidden cards stop ticking.
            updateSeekbarListening();
            // Keep the pinned/visible session's page on screen when the set changes: the
            // page is located by SESSION TOKEN (the visible card the user is looking at),
            // never by index — an index anchor after a reorder would show a DIFFERENT
            // player than the one the user had on screen. On the home-return reorder —
            // or when the active playing session's card was just inserted at the front —
            // the ACTIVE (playing) player is shown instead — see anchorCarousel.
            anchorCarousel(reorder || anchoredToNewActive);
        } finally {
            mRebuilding = false;
        }
    }

    /**
     * trebufork: applies a new card order instantly (used while a swipe gesture is active
     * — the touch pipeline must keep its page — and as the hidden middle step of the
     * animated reorder).
     */
    private void applyNewOrder(java.util.List<ScrollableMediaCardView> newCards,
            java.util.List<MediaSession.Token> newTokens, int padding) {
        mCards.clear();
        mCards.addAll(newCards);
        mCardTokens.clear();
        mCardTokens.addAll(newTokens);
        relayoutCards(padding);
    }

    /** Re-adds the cards in current mCards order with correct page widths/margins. */
    private void relayoutCards(int padding) {
        mCardContent.removeAllViews();
        for (int i = 0; i < mCards.size(); i++) {
            ScrollableMediaCardView card = mCards.get(i);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    mLastContentWidth > 0 ? mLastContentWidth
                            : ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = i == mCards.size() - 1 ? 0 : padding;
            mCardContent.addView(card, lp);
        }
        mPageIndicator.setNumPages(mCards.size());
        if (mScrollHandler != null) {
            mScrollHandler.onPlayersChanged(
                    mScrollView.getWidth() > 0 ? mScrollView.getWidth() + padding : 0);
        }
    }

    //
    // trebufork: reorder gating. The carousel reorders ONLY on the "user returned to the
    // desktop" rebuilds: the flag is passed as a parameter (reorderOnHomeReturn) from
    // exactly two call sites — window focus regained and a launcher transition completing
    // into NORMAL. Every other rebuild (session events, playback changes, play/pause
    // taps) passes false and keeps the current card order verbatim. A shared boolean
    // field was deliberately NOT used: a stale armed flag consumed by a later unrelated
    // rebuild reordered pages in front of the user while they were interacting.

    /**
     * Port of MediaCarouselController.updateSeekbarListening(visibleToUser): feeds each
     * card its visibility so only the visible one runs its progress extrapolation tick.
     */
    private void updateSeekbarListening() {
        for (int i = 0; i < mCards.size(); i++) {
            mCards.get(i).setVisibleToUser(i == mCarouselIndex);
        }
    }

    @Nullable
    private ScrollableMediaCardView findCard(MediaSession.Token token) {
        for (int i = 0; i < mCardTokens.size(); i++) {
            if (mCardTokens.get(i).equals(token)) {
                return mCards.get(i);
            }
        }
        return null;
    }

    // ----------------------------------------------------------------------
    // Scaled row sizing (see ScrollableResizableRow / ScrollableWidgetResizeFrame)
    // ----------------------------------------------------------------------

    @Override
    public View getWidgetView() {
        return this;
    }

    @Override
    public void setScales(float widthScale, float heightScale) {
        if (widthScale <= 0f) {
            widthScale = 1f;
        }
        // Never let the card cover the alphabet index on the right.
        widthScale = Math.min(widthScale, MAX_WIDTH_SCALE);
        if (heightScale <= 0f) {
            heightScale = 1f;
        }
        if (mWidthScale != widthScale || mHeightScale != heightScale) {
            mWidthScale = widthScale;
            mHeightScale = heightScale;
            mScrollView.setHeightScale(heightScale);
            requestLayout();
        }
    }

    @Override
    public void setPositionX(float positionX) {
        positionX = Math.max(0f, Math.min(1f, positionX));
        if (mPositionX != positionX) {
            mPositionX = positionX;
            requestLayout();
        }
    }

    /**
     * trebufork: the user is resizing the row with the frame handles — let the pinned
     * layout height follow the drag live (onMeasure adopts the natural height while this
     * flag is set); on release the current size becomes the new pinned one.
     */
    @Override
    public void setLiveResize(boolean active) {
        mLiveResize = active;
        requestLayout();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        if (width == 0) {
            setMeasuredDimension(width, 0);
            return;
        }
        // The carousel is the single child; measure it at the scaled width so the
        // ConstraintLayout inside each card resolves all its constraints at the final
        // size. Each card is measured at EXACTLY this width (the shade measures every
        // player at the carousel width too — MediaCarouselController.setCarouselBounds +
        // the media_player width WRAP_CONTENT on the TransitionLayout).
        int contentWidth = Math.round(width * mWidthScale);
        int padding = getResources().getDimensionPixelSize(R.dimen.scrollable_media_padding);
        if (contentWidth != mLastContentWidth) {
            mLastContentWidth = contentWidth;
            for (int i = 0; i < mCards.size(); i++) {
                LinearLayout.LayoutParams lp =
                        (LinearLayout.LayoutParams) mCards.get(i).getLayoutParams();
                lp.width = contentWidth;
                lp.rightMargin = i == mCards.size() - 1 ? 0 : padding;
            }
            if (mScrollHandler != null && contentWidth > 0) {
                // One page = one card width + its end margin.
                mScrollHandler.onPlayersChanged(contentWidth + padding);
            }
        }
        // Measure the scroll view exactly at the card width: this is the carousel
        // viewport. Height is UNSPECIFIED so it takes the card's natural height; the
        // user height scale is applied inside the scroll view itself.
        mScrollView.measure(
                MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        // The page indicator overlays the card's bottom edge; measure it too (it is
        // positioned manually in onLayout).
        mPageIndicator.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED);
        // trebufork: the row's natural height is whatever the active content is — the
        // carousel (card) or the "no active players" strip. NO pinning, NO overflow: the
        // row takes its real size and the LIST compensates the delta by scrolling (see
        // onSizeChanged) — the standard expand-with-scroll model: relative distances
        // between the elements above are preserved, elements below never move.
        int naturalHeight;
        if (mScrollView.getVisibility() == VISIBLE) {
            // The scroll view already applies the user height scale in its own onMeasure —
            // its measured height IS the row's natural height (no second multiplication).
            naturalHeight = mScrollView.getMeasuredHeight();
        } else if (mEmptyStub.getVisibility() == VISIBLE) {
            naturalHeight = Math.round(mEmptyStub.getMeasuredHeight() * mHeightScale);
        } else {
            naturalHeight = 0;
        }
        int height = naturalHeight;
        // trebufork: a height change while the desktop is NOT at a stable, focused NORMAL
        // home would disturb whatever is animating — most importantly the APP-OPEN
        // animation, which in Quickstep runs WITHOUT a StateManager transition (the state
        // stays NORMAL), so isInTransition() alone never covered it (the row grew in one
        // frame over the flying window — the regression the user re-reported). The
        // criterion is the full "stable home" check; the new natural height is adopted
        // later — invisibly while the launcher is hidden (background settle), or at idle
        // home where the onSizeChanged scroll compensation absorbs it.
        boolean launcherStable = false;
        try {
            Launcher launcher = Launcher.getLauncher(getContext());
            launcherStable = (launcher.getActivityFlags()
                    & com.android.launcher3.BaseActivity.ACTIVITY_STATE_WINDOW_FOCUSED) != 0
                    && !launcher.getStateManager().isInTransition()
                    && launcher.getStateManager().getState() == LauncherState.NORMAL;
        } catch (ClassCastException | IllegalStateException ignored) {
            // No launcher context (preview): behave normally.
            launcherStable = true;
        }
        if (launcherStable || mLiveResize || mLastIdleHeight < 0) {
            mLastIdleHeight = height;
        } else {
            // Pin: keep the last idle height during the animation/hidden period.
            height = mLastIdleHeight;
            if (!launcherVisible()) {
                // Background settle: nobody sees the launcher — adopt the natural height
                // now; onSizeChanged scroll-compensates while hidden, so returning home
                // shows correct geometry with no visible jump.
                mLastIdleHeight = height = naturalHeight;
            }
        }
        // trebufork: a height change AT IDLE HOME is ANIMATED (220ms, fast_out_slow_in):
        // each frame reports the interpolated height, and the per-frame onSizeChanged
        // delta scroll-compensates the list — the clock and the elements above glide,
        // the rows below stay. No one-frame jumps in either direction. Hidden launcher:
        // snap silently (an animation nobody sees is a wasted one).
        if (!mLiveResize && height != mLastAnimatedHeight) {
            boolean alreadyAnimatingToTarget =
                    mHeightAnimator != null && mAnimatedTarget == height;
            if (!alreadyAnimatingToTarget) {
                if (launcherVisible()) {
                    startHeightAnimation(mLastAnimatedHeight, height);
                } else {
                    mLastAnimatedHeight = height;
                }
            }
        }
        // The animator drives the reported height frame by frame (the intermediate
        // values ARE this measure's result until it completes).
        if (mHeightAnimator != null) {
            height = (int) mHeightAnimator.getAnimatedValue();
        }
        if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            height = MeasureSpec.getSize(heightMeasureSpec);
        }
        setMeasuredDimension(width, height);
    }

    /**
     * trebufork: the expand-with-scroll compensation. The row's size CHANGES when a
     * player appears (grows) or the last one despawns (collapses to the placeholder);
     * the elements BELOW the row keep their absolute screen positions only if the list
     * scrolls by exactly the delta — with a top-anchored row its top edge is the anchor
     * the list scroll is measured against, so the delta between the old and new heights
     * is exactly the scroll compensation the standard insert-with-scroll model needs.
     * Relative distances above the row stay identical; the rows below never move.
     */
    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        int delta = h - oldh;
        // oldh == 0: first measure (nothing to compensate). mLiveResize: the user is
        // dragging the resize frame — the rows below follow the drag, standard behavior,
        // no scroll compensation.
        if (delta == 0 || oldh == 0 || mLiveResize) {
            return;
        }
        android.util.Log.d("TrebuforkMedia", "row size " + oldh + " -> " + h
                + " scroll-compensate " + delta);
        // The delta is converted by mDeltaConverter on THIS frame's pre-draw — after
        // the layout completes but BEFORE the draw, so the compensation is applied with
        // zero delay (a posted scrollBy drew one uncompensated frame: the one-frame lag
        // the user could feel). NEVER scroll synchronously here: onSizeChanged runs
        // INSIDE the layout pass, and a scrollBy at that moment corrupts the RecyclerView
        // draw state — the children are not re-laid-out and not redrawn, leaving a blank
        // desktop until the next touch (the "all icons disappear" report).
        mPendingDelta += delta;
        View list = getScrollableList();
        if (list instanceof androidx.recyclerview.widget.RecyclerView rv
                && !mConverterInstalled) {
            android.view.ViewTreeObserver observer = rv.getViewTreeObserver();
            if (observer.isAlive()) {
                observer.addOnPreDrawListener(mDeltaConverter);
                mConverterInstalled = true;
            }
        }
    }

    // trebufork: per-frame deltas accumulate here (during an animated grow/collapse
    // every measure pass reports a few more px) and are converted to a scroll or a
    // spacer by mDeltaConverter in the SAME frame they arrive.
    private int mPendingDelta;
    // A spacer's padding lands in a LATER layout than the frame that created it; until
    // then a translation on the list holds the visuals, and this flag schedules the
    // conversion (hold → scroll swap) on the first pre-draw after a layout that actually
    // included the padding (no layout pending anymore).
    private boolean mSpacerLayoutPending;
    // How much of the BOTTOM spacer has already been converted to real scroll offset.
    private int mSpacerScrolled;
    private boolean mConverterInstalled;

    /**
     * trebufork: the same-frame converter. Runs on the pre-draw phase — after the
     * frame's layout completes but before it is drawn — so every compensation below is
     * pixel-exact with zero delay. Boundary cases create a padding spacer whose layout
     * lands on the NEXT frame; a translationY holds the compensated visuals until
     * then, and this listener stays installed for one more pre-draw to convert the
     * hold into real scroll/padding state with no visible change at the swap.
     */
    private final android.view.ViewTreeObserver.OnPreDrawListener mDeltaConverter =
            new android.view.ViewTreeObserver.OnPreDrawListener() {
                @Override
                public boolean onPreDraw() {
                    if (!(getScrollableList()
                            instanceof androidx.recyclerview.widget.RecyclerView rv)) {
                        mPendingDelta = 0;
                        mSpacerLayoutPending = false;
                        mConverterInstalled = false;
                        return true;
                    }
                    if (mSpacerLayoutPending) {
                        if (rv.isLayoutRequested()) {
                            // The spacer's padding has NOT been laid out yet (it was set
                            // during this frame's layout phase, which already ran): keep
                            // the translation hold one more frame — dropping it now would
                            // draw the frame uncompensated (the partial-shift report).
                            return true;
                        }
                        // A layout has included the padding: swap the visual hold for
                        // the real state — every visible pixel is identical on both sides.
                        mSpacerLayoutPending = false;
                        if (mCompensationPadding > mSpacerScrolled) {
                            rv.scrollBy(0, mCompensationPadding - mSpacerScrolled);
                            mSpacerScrolled = mCompensationPadding;
                        }
                        rv.setTranslationY(0);
                        mConverterInstalled = false;
                        rv.getViewTreeObserver().removeOnPreDrawListener(this);
                        return true;
                    }
                    if (mPendingDelta == 0) {
                        mConverterInstalled = false;
                        rv.getViewTreeObserver().removeOnPreDrawListener(this);
                        return true;
                    }
                    int delta = mPendingDelta;
                    mPendingDelta = 0;
                    if (!launcherVisible()) {
                        // Nobody sees this height change: adopt the natural layout and
                        // drop any spacers accumulated for the visible session.
                        resetListSpacers(rv);
                        mConverterInstalled = false;
                        rv.getViewTreeObserver().removeOnPreDrawListener(this);
                        return true;
                    }
                    if (mListBasePaddingTop < 0) {
                        mListBasePaddingTop = rv.getPaddingTop();
                        mListBasePaddingBottom = rv.getPaddingBottom();
                        mListBaseClipToPadding = rv.getClipToPadding();
                    }
                    // GROW: the scroll room below is consumed FIRST (same-frame
                    // scrollBy — exact), and only the remainder that would clamp at the
                    // bottom goes to a spacer. The old all-or-nothing boundary check
                    // leaked the clamped part whenever the list was merely NEAR the
                    // boundary (a partial shift of the full delta).
                    if (delta > 0) {
                        int viewport = rv.getHeight() - rv.getPaddingTop()
                                - rv.getPaddingBottom();
                        int roomBelow = rv.computeVerticalScrollRange()
                                - rv.computeVerticalScrollOffset() - viewport;
                        int consume = Math.min(delta, Math.max(roomBelow, 0));
                        int remainder = delta - consume;
                        if (consume > 0) {
                            rv.scrollBy(0, consume);
                        }
                        if (remainder > 0) {
                            mCompensationPadding += remainder;
                            rv.setClipToPadding(false);
                            rv.setPadding(rv.getPaddingLeft(), rv.getPaddingTop(),
                                    rv.getPaddingRight(),
                                    rv.getPaddingBottom() + remainder);
                            mSpacerLayoutPending = true;
                            // Hold the cumulative uncompensated growth: the padding is
                            // invisible (below the viewport) until scrolled, so the hold
                            // is the full spacer total minus what is already scrolled.
                            rv.setTranslationY(
                                    -(mCompensationPadding - mSpacerScrolled));
                            rv.removeOnScrollListener(mCompensationSpacerHider);
                            rv.addOnScrollListener(mCompensationSpacerHider);
                            android.util.Log.d("TrebuforkMedia", "grow: scroll " + consume
                                    + " + bottom spacer " + remainder);
                            return true; // stay installed: convert after the layout
                        }
                        android.util.Log.d("TrebuforkMedia",
                                "row scroll-compensate " + delta);
                        mConverterInstalled = false;
                        rv.getViewTreeObserver().removeOnPreDrawListener(this);
                        return true;
                    }
                    // COLLAPSE: the scroll offset is consumed FIRST (content slides
                    // down), and only the remainder that would clamp at the top goes to
                    // a top spacer — extra top padding pushes the content DOWN instead:
                    // the clock slides down to where the player was, the icons below
                    // never move. The spacer is consumed imperceptibly as the user
                    // swipes down (mTopPaddingConsumer).
                    int roomAbove = rv.computeVerticalScrollOffset();
                    int consume = Math.min(-delta, Math.max(roomAbove, 0));
                    int remainder = -delta - consume;
                    if (consume > 0) {
                        rv.scrollBy(0, -consume);
                    }
                    if (remainder > 0) {
                        mTopCompensationPadding += remainder;
                        rv.setClipToPadding(false);
                        rv.setPadding(rv.getPaddingLeft(),
                                rv.getPaddingTop() + remainder,
                                rv.getPaddingRight(), rv.getPaddingBottom());
                        mSpacerLayoutPending = true;
                        // The padding does the cumulative visible work once its layout
                        // lands; the hold bridges exactly the current frame's remainder.
                        rv.setTranslationY(remainder);
                        rv.removeOnScrollListener(mTopPaddingConsumer);
                        rv.addOnScrollListener(mTopPaddingConsumer);
                        android.util.Log.d("TrebuforkMedia", "collapse: scroll " + consume
                                + " + top spacer " + remainder);
                        return true; // stay installed: drop the hold after the layout
                    }
                    android.util.Log.d("TrebuforkMedia",
                            "row scroll-compensate " + delta);
                    mConverterInstalled = false;
                    rv.getViewTreeObserver().removeOnPreDrawListener(this);
                    return true;
                }
            };

    // trebufork: extra scroll-range padding currently added to the list while the row
    // changed size at a scroll boundary (see compensateListScroll): mCompensationPadding
    // at the BOTTOM (the row grew with the list pinned at the end), mTopCompensationPadding
    // at the TOP (the row collapsed with the list pinned at the top — a negative scrollBy
    // clamps at zero, so the content is pushed DOWN by top padding instead: the clock
    // slides down to where the player was, the icons below stay). Both spacers are
    // consumed silently on the user's next swipe in the freeing direction.
    private int mCompensationPadding;
    private int mTopCompensationPadding;
    // The list's own padding/clip state, captured before the first spacer is added so
    // everything can be restored at once (an invisible state change resets both).
    private int mListBasePaddingTop = -1;
    private int mListBasePaddingBottom = -1;
    private boolean mListBaseClipToPadding = true;

    private final androidx.recyclerview.widget.RecyclerView.OnScrollListener
            mCompensationSpacerHider =
            new androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
                @Override
                public void onScrolled(androidx.recyclerview.widget.RecyclerView rv,
                        int dx, int dy) {
                    if (mCompensationPadding <= 0) {
                        rv.removeOnScrollListener(this);
                        return;
                    }
                    // The spacer (extra bottom padding) is invisible once the viewport's
                    // bottom edge no longer reaches it: the user swiped down far enough.
                    // Shrink the padding back — the content below the viewport shrinks,
                    // nothing on screen moves, the scroll range returns to normal.
                    int viewportHeight = rv.getHeight()
                            - rv.getPaddingTop() - rv.getPaddingBottom();
                    int rangeWithoutSpacer = rv.computeVerticalScrollRange()
                            - mCompensationPadding;
                    int scrollY = rv.computeVerticalScrollOffset();
                    if (scrollY + viewportHeight < rangeWithoutSpacer) {
                        rv.setPadding(rv.getPaddingLeft(), rv.getPaddingTop(),
                                rv.getPaddingRight(), rv.getPaddingBottom()
                                        - mCompensationPadding);
                        mCompensationPadding = 0;
                        rv.removeOnScrollListener(this);
                        android.util.Log.d("TrebuforkMedia",
                                "compensation spacer hidden");
                    }
                }
            };

    // trebufork: consumes the TOP spacer (mTopPaddingConsumer): any positive scroll
    // offset means the top of the content (the spacer strip) is partially off-screen, so
    // removing that much padding and rolling the scroll back by the same amount keeps
    // every visible pixel identical — the spacer vanishes imperceptibly as the user
    // swipes down.
    private final androidx.recyclerview.widget.RecyclerView.OnScrollListener
            mTopPaddingConsumer =
            new androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
                @Override
                public void onScrolled(androidx.recyclerview.widget.RecyclerView rv,
                        int dx, int dy) {
                    if (mTopCompensationPadding <= 0) {
                        rv.removeOnScrollListener(this);
                        return;
                    }
                    int scrollY = rv.computeVerticalScrollOffset();
                    if (scrollY > 0) {
                        int consume = Math.min(mTopCompensationPadding, scrollY);
                        mTopCompensationPadding -= consume;
                        rv.setPadding(rv.getPaddingLeft(), rv.getPaddingTop() - consume,
                                rv.getPaddingRight(), rv.getPaddingBottom());
                        rv.scrollBy(0, -consume);
                        if (mTopCompensationPadding <= 0) {
                            rv.setClipToPadding(mListBaseClipToPadding);
                            rv.removeOnScrollListener(this);
                            android.util.Log.d("TrebuforkMedia",
                                    "top spacer consumed");
                        }
                    }
                }
            };



    /** trebufork: drops both spacers and restores the list's original padding/clip. */
    private void resetListSpacers(androidx.recyclerview.widget.RecyclerView rv) {
        // Cancel anything the same-frame converter still owes: pending deltas and a
        // held translation would otherwise surface on a desktop nobody expects.
        mPendingDelta = 0;
        mSpacerLayoutPending = false;
        mSpacerScrolled = 0;
        rv.setTranslationY(0);
        if (mCompensationPadding == 0 && mTopCompensationPadding == 0) {
            return;
        }
        android.util.Log.d("TrebuforkMedia", "spacers reset (hidden state change)");
        if (mListBasePaddingTop >= 0) {
            rv.setPadding(rv.getPaddingLeft(), mListBasePaddingTop,
                    rv.getPaddingRight(), mListBasePaddingBottom);
            rv.setClipToPadding(mListBaseClipToPadding);
        }
        mCompensationPadding = 0;
        mTopCompensationPadding = 0;
        rv.removeOnScrollListener(mCompensationSpacerHider);
        rv.removeOnScrollListener(mTopPaddingConsumer);
        mListBasePaddingTop = -1;
        mListBasePaddingBottom = -1;
    }

    /** The ScrollableAppsView list this row sits in, or null (preview). */
    @Nullable
    private View getScrollableList() {
        android.view.ViewParent p = getParent();
        while (p != null && !(p instanceof androidx.recyclerview.widget.RecyclerView)) {
            p = p.getParent();
        }
        return p instanceof androidx.recyclerview.widget.RecyclerView ? (View) p : null;
    }

    /**
     * trebufork: kept for the app-launch call sites (QuickstepLauncher freezes the row
     * before capturing icon bounds). Freezes a RUNNING height animation at its current
     * value (the frozen height becomes the last reported one): the flying window must
     * not chase a moving desktop. The pending natural height is adopted by the regular
     * idle-home re-measure after the user returns.
     */
    public void freezeHeightAnimation() {
        if (mHeightAnimator == null) {
            return;
        }
        int frozen = (int) mHeightAnimator.getAnimatedValue();
        mHeightAnimator.cancel();
        mHeightAnimator = null;
        mLastAnimatedHeight = frozen;
        requestLayout();
    }

    /**
     * trebufork: animates the row between its current reported height and the new one.
     * The animator drives onMeasure through mHeightAnimator until it completes; every
     * intermediate height change is absorbed by the onSizeChanged scroll compensation.
     */
    private void startHeightAnimation(int from, int to) {
        if (from < 0 || from == to) {
            mLastAnimatedHeight = to;
            mAnimatedTarget = -1;
            return;
        }
        if (mHeightAnimator != null) {
            mHeightAnimator.cancel();
            mHeightAnimator = null;
        }
        ValueAnimator anim = ValueAnimator.ofInt(from, to);
        anim.setDuration(220);
        anim.setInterpolator(AnimationUtils.loadInterpolator(getContext(),
                android.R.interpolator.fast_out_slow_in));
        anim.addUpdateListener(a -> requestLayout());
        anim.addListener(new AnimatorListenerAdapter() {
            private boolean mCancelled;

            @Override
            public void onAnimationCancel(Animator animation) {
                mCancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                mHeightAnimator = null;
                mAnimatedTarget = -1;
                if (!mCancelled) {
                    mLastAnimatedHeight = to;
                }
                requestLayout();
            }
        });
        mHeightAnimator = anim;
        mAnimatedTarget = to;
        mLastAnimatedHeight = from;
        anim.start();
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        // trebufork: the rebuilds are handled by the source listeners (with the
        // transition-only deferral); focus changes only need a re-layout for the
        // placeholder show/hide (see updatePlaceholderVisibility).
        android.util.Log.d("TrebuforkMedia", "row focus changed=" + hasWindowFocus);
        if (!hasWindowFocus) {
            // trebufork: while the launcher is REALLY in the background (an app is in the
            // foreground — state_window_focused was actually owned by another task) the
            // carousel behaves like the shade — the most recently playing session wins.
            // The shade's peek/expand also steals focus in a quick burst; treating that as
            // "left home" dropped the user's pin and reshuffled the active pick on every
            // shade gesture. Gate on the launcher's own resumed/window-focused state.
            boolean leftHome = false;
            try {
                com.android.launcher3.BaseActivity activity =
                        com.android.launcher3.BaseActivity.fromContext(getContext());
                leftHome = !activity.isStarted() || !activity.hasBeenResumed();
            } catch (ClassCastException | IllegalStateException e) {
                // Not in a launcher activity context: keep the current pin.
            }
            if (mSource != null && leftHome) {
                mSource.clearPin();
            }
            if (leftHome) {
                // trebufork: the "no active players" placeholder lives only on the
                // desktop — hide it the moment the user leaves home (the next home-return
                // rebuild re-shows it when the list is still empty).
                updatePlaceholderVisibility();
                // Any pending scroll-range spacers belong to the visible desktop session:
                // while the launcher is hidden the user cannot swipe them away, so they
                // are dropped now (see compensateListScroll).
                if (getScrollableList()
                        instanceof androidx.recyclerview.widget.RecyclerView rv) {
                    resetListSpacers(rv);
                }
            }
        }
    }

    /** trebufork: registers once; every completed launcher transition re-checks the height. */
    private void registerStableHeightTrigger() {
        Launcher launcher;
        try {
            launcher = Launcher.getLauncher(getContext());
        } catch (ClassCastException | IllegalStateException e) {
            return;
        }
        launcher.getStateManager().addStateListener(
                new StateManager.StateListener<LauncherState>() {
                    @Override
                    public void onStateTransitionStart(LauncherState toState) {
                        // trebufork: the transition INTO home is the "user is coming
                        // back" moment — arm the home-return reorder at the START of the
                        // home animation so the pages are already in their final order
                        // when the workspace becomes visible. A pure reorder keeps the
                        // height and applies in the background; a pending card-set change
                        // waits for the transition to end (the deferral above).
                        if (toState == LauncherState.NORMAL) {
                            post(() -> rebuildCarouselWhenIdle(true));
                        }
                    }

                    @Override
                    public void onStateTransitionComplete(LauncherState finalState) {
                        if (finalState == LauncherState.NORMAL) {
                            // A completed transition into home: the height is free to
                            // change again (mLastIdleHeight re-arms in onMeasure) and a
                            // deferred card-set change (a player killed from the
                            // launcher's own recents) drains right away.
                            post(ScrollableMediaRowView.this::requestLayout);
                            post(() -> rebuildCarouselWhenIdle(true));
                        }
                    }
                });
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int rowWidth = r - l;
        int rowHeight = b - t;
        int contentWidth = Math.round(rowWidth * mWidthScale);
        int freeSpace = Math.max(0, rowWidth - contentWidth);
        int offsetX = Math.round(freeSpace * mPositionX);
        if (mEmptyStub.getVisibility() == VISIBLE) {
            // trebufork: the "no active players" strip fills the (now compact) row.
            int stubWidth = Math.min(contentWidth, mEmptyStub.getMeasuredWidth());
            mEmptyStub.layout(offsetX, 0, offsetX + stubWidth, rowHeight);
        }
        if (mScrollView.getVisibility() != GONE) {
            int childWidth = Math.min(contentWidth, mScrollView.getMeasuredWidth());
            // trebufork: TOP-ANCHOR the carousel inside its real row bounds. The row is
            // exactly as tall as the (scaled) carousel now — no overflow, no clipping
            // games: everything above and below keeps its place, and the row's size
            // change is absorbed by the list scroll compensation (onSizeChanged).
            int childHeight = Math.min(rowHeight, mScrollView.getMeasuredHeight());
            mScrollView.layout(offsetX, 0, offsetX + childWidth, childHeight);
        }
        // The page indicator overlays the carousel's bottom edge, inside the row bounds.
        int indicatorWidth = mPageIndicator.getMeasuredWidth();
        int indicatorHeight = mPageIndicator.getMeasuredHeight();
        int indicatorX = offsetX + (contentWidth - indicatorWidth) / 2;
        mPageIndicator.layout(indicatorX, rowHeight - indicatorHeight - 4,
                indicatorX + indicatorWidth, rowHeight - 4);
    }

    /** Single background thread for the Monet scheme extraction (like mBackgroundExecutor). */
    private static final class Executors {
        static final java.util.concurrent.ExecutorService SINGLE =
                java.util.concurrent.Executors.newSingleThreadExecutor(
                        r -> {
                            Thread t = new Thread(r, "trebufork-monet");
                            t.setPriority(Thread.NORM_PRIORITY - 1);
                            return t;
                        });
    }
}
