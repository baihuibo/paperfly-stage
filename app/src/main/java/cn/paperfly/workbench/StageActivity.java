package cn.paperfly.workbench;

import android.app.Activity;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import cn.paperfly.workbench.model.WorkspaceCard;
import cn.paperfly.workbench.model.AppDisplayProfile;
import cn.paperfly.workbench.model.AppTarget;
import cn.paperfly.workbench.model.DockEntry;
import cn.paperfly.workbench.model.WorkspaceOptions;
import cn.paperfly.workbench.model.WindowPlacement;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.Choreographer;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import cn.paperfly.workbench.ParallelLayout.Axis;
import cn.paperfly.workbench.data.WorkspacePersistence;
import cn.paperfly.workbench.model.MenuPreferences;
import cn.paperfly.workbench.model.WorkspaceDraft;
import cn.paperfly.workbench.model.WorkspaceDefinition;
import cn.paperfly.workbench.model.WorkspaceLibrary;
import cn.paperfly.workbench.model.WorkspaceLibrary.PortraitChoice;
import cn.paperfly.workbench.model.WorkspaceStyle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Persistent live surfaces share one scene. A swap never restores an OEM freeform task. */
public final class StageActivity extends Activity {
    private static final long INTERACTION_FRAME_GRACE_MS=1200;
    private static final long PORTRAIT_PROBE_INTERVAL_MS=1000;
    private static final long LEGACY_FULLSCREEN_SETTLE_MS=240;
    private static final long LEGACY_FULLSCREEN_REVERSE_SETTLE_MS=720;
    private static final long LEGACY_FULLSCREEN_PREVIEW_GRACE_MS=360;
    private static java.lang.ref.WeakReference<StageActivity> active=new java.lang.ref.WeakReference<>(null);
    static void holdForPin(){StageActivity current=active.get();if(current==null)return;current.externalPicker=true;
        current.main.postDelayed(()->{if(current.imagePicking||current.ending)return;current.externalPicker=false;if(current.paused)current.leave();},1500);}
    static boolean resumeRetained(android.content.Context from){StageActivity current=active.get();
        if(current==null||current.ending||current.isFinishing())return false;
        from.startActivity(new Intent(from,StageActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT|Intent.FLAG_ACTIVITY_SINGLE_TOP));return true;
    }
    static void closeForLaunch(){StageActivity current=active.get();if(current!=null&&!current.ending)current.leave();}
    private final IBinder session=new Binder();
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final ExecutorService sampler=Executors.newSingleThreadExecutor();
    private final ExecutorService icons=Executors.newSingleThreadExecutor();
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Set<Integer> stageSurfaceFailures=new HashSet<>();
    private int stageSurfaceGeneration;
    private boolean stageSurfacesParked,stageSurfaceResumePending,stageReclaimPending,stageReclaimRunning,stageBackgroundPrepared;
    private AppWindow deferredStageSelection;
    private Runnable deferredStageSelectionAfter;
    private final CardSession slots=new CardSession();
    private final List<AppWindow> windows=new ArrayList<>();
    // Fork change: remembers the actual order in which cards were focused so dismissing the
    // current app can return to the previously used one (or an empty shell).
    private final FocusHistory focusHistory=new FocusHistory(16);
    // Fork addition: service notifies us when the focused app has exited its display.
    private final IWindowExitCallback exitCallback=new IWindowExitCallback.Stub() {
        @Override public void onWindowExited(int displayId) {
            main.post(()->handleWindowExited(displayId));
        }
    };
    private boolean exitCallbackRegistered;
    private final WindowLoadQueue<LoadRequest> loads=new WindowLoadQueue<>();
    private final Runnable loadTick=this::advanceLoads;
    private boolean restoring;
    private final Runnable bridgeListener=this::connect;
    private IWorkbenchService service;
    private FrameLayout scene;
    private InsetBackdropHost backdropHost;
    private FrameLayout addCard,addBadge;
    private GradientDrawable addCardBackground,addBadgeBackground;
    private View addBadgeIcon;
    private SplitDivider splitDivider;
    private final ParallelSession parallelTiles=new ParallelSession();
    private ParallelDividers parallelDividers;
    private float parallelResizePreview,parallelResizePending;
    private Axis parallelResizeAxis;
    private boolean parallelResizeFramePending;
    private final Choreographer.FrameCallback parallelResizeFrame=time->{
        parallelResizeFramePending=false;
        if(parallelResizeAxis!=null){
            parallelResizePreview=parallelResizePending;
            applyParallelResizePreview();
        }
    };
    private ValueAnimator parallelResizeReturn;
    private WorkspaceCard splitPreview;
    private boolean splitCommitting;
    // Retain the displayed rectangle across a close and its asynchronous canvas commit.
    private boolean liveReflow;
    private final StageCardPose addCardPose=new StageCardPose();
    private final android.graphics.Rect addCardClip=new android.graphics.Rect();
    private boolean addCardClipApplied;
    private Button restoreButton;
    private ParallelDockHandle parallelTools;
    private ParallelWindowControls parallelWindowControls;
    private final int[] controlLocation=new int[2];
    private AppPanel appPanel;
    private android.app.Dialog activeDialog,memoryDialog,stageMenuDialog;
    private LinearLayout memoryRows,powerRows;
    private StageControls toolbar;
    private StageDock dock;
    private DockDragOverlay dockDragOverlay;
    private StageDock.Item activeDockDragItem;
    private DockPopover dockPopover;
    private AppMetadataReader metadataReader;
    private PortraitLayoutHint portraitHint;
    private Map<String,PortraitChoice> portraitChoices=Collections.emptyMap();
    private Map<String,AppDisplayProfile> displayProfiles=Collections.emptyMap();
    private final Set<String> savingPortraitChoices=new HashSet<>();
    private boolean portraitProbePending;
    private long lastTouchUpAt;
    private final ActivityProbePolicy activityProbe=new ActivityProbePolicy();
    private final Runnable portraitTick=this::checkPortraitCompatibility;
    private final Runnable checkInputStatusTask=this::checkInputStatus;
    private final java.util.function.Predicate<MotionEvent> dispatchStageTouchRef=this::dispatchStageTouch;
    private final java.util.function.Predicate<MotionEvent> dispatchBackTouchRef=this::dispatchBackTouch;
    private final java.util.function.Predicate<MotionEvent> superDispatchTouchRef=super::dispatchTouchEvent;
    private DockFolderEditor dockFolders;
    private DockCatalog dockCatalog;
    private PackageEvents packageEvents;
    private StageTouchGestures touchGestures;private boolean touchGesturesEnabled=true;
    private final RecentEntry dockRecents=new RecentEntry();
    private final List<String> recentDockApps=new ArrayList<>();
    private final DockAutoHide dockVisibility=new DockAutoHide(this::dockVisibilityChanged);
    private View dockReveal;

    private boolean dockShown=true,railDragArmed,railDragDirect,dockDragging;
    private final Runnable armRailDrag=()->{if(this.trackingRail&&this.touchedSide!=null&&this.railGesture.tap()){beginRailDrag(false);notice("拖到主区域加入当前组");}};
    private AppWindow movingWindow;
    private WindowPlacement dragOriginal;
    private float dragX,dragY;

    private boolean resizing;
    private final RailActivityPolicy railActivity=new RailActivityPolicy();
    private int railActivityCalls;
    private final StagePresentation presentation=new StagePresentation();
    private final StageFullscreenMotion fullscreenMotion=new StageFullscreenMotion();
    private final android.view.ViewTreeObserver.OnPreDrawListener fullscreenLayout=this::layoutFullscreenFrame;
    private android.graphics.Insets fullscreenInsets=android.graphics.Insets.NONE;
    private boolean applyingFullscreenLayout;
    private String fullscreenContentCard;
    private final StageKeyboard keyboard=new StageKeyboard();
    private final InputFocusGate focusGate=new InputFocusGate();
    private boolean touchForwardedDown;
    private AppWindow parallelFocus;
    private ParallelSelection parallelSelection;
    private record ParallelSelection(AppWindow window,String targetCardId,boolean drop,boolean addedForDrop) {}
    private String parallelDropTarget,parallelDropSourceId,parallelDropLabel,parallelDropDebug="";
    private AppWindow parallelDragWindow;
    private String parallelDragCardId;
    private float parallelDragStartX,parallelDragStartY;
    private StageLayout.Bounds parallelDragOrigin;
    private int parallelInsertPreviewSlot=-1;
    private boolean parallelLayoutChanged;
    private int canvasGeneration;
    private Bundle memoryReport;
    private boolean sampling;
    private int memoryGeneration;
    private final MemorySamplingPolicy memorySampling=new MemorySamplingPolicy();
    private final Runnable memoryTick=this::sampleMemory;
    private final PowerMonitorPolicy powerMonitor=new PowerMonitorPolicy();
    private final Runnable powerTick=this::samplePower;
    private boolean powerSampling,powerOverlayEnabled;
    private PowerOverlayView powerOverlay;
    private RailGesture railGesture;
    private TopRailHandle topRailHandle;
    private AppWindow touchedSide;
    private boolean trackingRail,touchedAddCard,railDismissHapticTriggered;
    private final int[] railOrigin=new int[2];
    private float railOffset,gestureOffset,gestureWidth,gestureHeight,gestureWindowLeft,gestureWindowRight,gestureWindowTop;
    private boolean animating,frameMoving;
    private long lastFrameNanos;
    private int animationFrames;
    private final Choreographer.FrameCallback animation=this::animateFrame;
    private int logicalWidth,logicalHeight,density,nextId,pendingSelection=-1,lastSceneWidth,lastSceneHeight;
    private boolean ending,started,stopped,keepScreenOnEnabled,keepScreenOnApplied;
    private AppTarget[] initial;
    private WorkspacePersistence persistence;
    private final CanvasBudget canvasBudget=new CanvasBudget();
    private WorkspaceDraft draft;
    private WorkspaceDefinition lastQueuedDraft;
    private MenuPreferences lastQueuedMenuPreferences;
    private WorkspaceStyle style=WorkspaceStyle.DEFAULT;
    private StageLayout geometry;
    private boolean geometryDockVisible,geometryDockAutoHide;
    private StageLayout canvasGeometry;
    private WorkspaceDefinition namingDefinition;
    private int namingCount=-1;
    private final java.util.Map<String,String> cardNames=new java.util.HashMap<>();
    private boolean saveErrorShown,externalPicker,layoutDirty,imagePicking,paused;
    private String pendingAppLockWindowId;
    private final WorkspaceBackground background=new WorkspaceBackground();
    private StageBackGesture backGesture;
    private StageRotationController rotationController;
    private ParallelEdgeGesture parallelEdgeGesture;
    private float parallelEdgeProgress;
    private HostImeLayer imeLayer;
    private HostTouchLayer touchLayer;
    private long lastDockInteractAt;
    private final StageRefreshRatePolicy refreshRatePolicy=new StageRefreshRatePolicy();
    private float appliedRefreshRate=-1f;
    private long totalLiveFrames,lastRefreshTouchAt,lastRefreshFrameCheckAt;
    private final Runnable relaxRefreshRate=()->syncHostRefreshRate(false);
    private boolean screenOffPaused;
    private int[] screenOffPausedDisplays;
    private android.content.BroadcastReceiver screenOffUnlockReceiver;
    private final Runnable deferredScreenOffHandoff=()->{
        if(stopped&&screenOffPaused&&!ending){
            screenOffPaused=false;
            screenOffPausedDisplays=null;
            snapshotStageTasks();
        }
    };
    private final java.util.LinkedHashSet<String> pendingPackageChanges=new java.util.LinkedHashSet<>();
    private boolean pendingFullPackageRefresh;
    private int backRequests;
    private String activeDefaultIme="";
    private android.database.ContentObserver defaultImeObserver;
    private boolean applyingImeCompatResize,applyingStyleLayout,pendingImeCompatResize;
    private final Runnable flushPendingImeCompat=this::flushPendingImeCompatResize;

    @Override public void onCreate(Bundle state){
        super.onCreate(state);active=new java.lang.ref.WeakReference<>(this);
        // Keep a focused host for physical-display navigation; live apps retain input ownership.
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        persistence=WorkspacePersistence.get(this);
        metadataReader=new AppMetadataReader(this);
        rotationController=new StageRotationController(this);
        activeDefaultIme=readDefaultInputMethod();
        android.graphics.Rect bounds=getWindowManager().getMaximumWindowMetrics().getBounds();
        CanvasSize initialSize=CanvasSize.from(bounds.width(),bounds.height(),getResources().getDisplayMetrics().densityDpi);
        logicalWidth=initialSize.width;logicalHeight=initialSize.height;density=initialSize.density;
        railGesture=new RailGesture(android.view.ViewConfiguration.get(this).getScaledTouchSlop());
        getWindow().setStatusBarColor(Color.TRANSPARENT);getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().setStatusBarContrastEnforced(false);getWindow().setNavigationBarContrastEnforced(false);
        getWindow().setNavigationBarDividerColor(Color.TRANSPARENT);
        getWindow().setDecorFitsSystemWindows(false);
        backdropHost=new InsetBackdropHost(this);
        backdropHost.setOnSceneLayoutSettled(this::onSceneBoundsSettled);
        scene=backdropHost.scene;scene.setClipChildren(false);
        portraitHint=new PortraitLayoutHint(this);
        scene.addView(portraitHint,new FrameLayout.LayoutParams(0,0));
        portraitHint.setTranslationZ(dp(47));
        backdropHost.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                style.backgroundColors()));setContentView(backdropHost);
        imeLayer=new HostImeLayer(this);
        touchLayer=new HostTouchLayer(this,new HostTouchLayer.Target(){
            @Override public boolean dispatchTouch(MotionEvent event){return StageActivity.this.dispatchTouchEvent(event);}
            @Override public boolean dispatchGenericMotion(MotionEvent event){return StageActivity.this.dispatchGenericMotionEvent(event);}
        });
        configureFullscreenWindow();
        if(getWindow().getInsetsController()!=null)getWindow().getInsetsController().setSystemBarsAppearance(0,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS|WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        toolbar=new StageControls(this,this::returnHome,this::windowMenu,()->applyAppearance(style,!parallelMode()));
        toolbar.setVisibility(View.INVISIBLE);
        scene.addView(toolbar,new FrameLayout.LayoutParams(dp(190),dp(48),Gravity.TOP));toolbar.setTranslationZ(dp(30));
        topRailHandle=new TopRailHandle(this,this::windowMenu);
        topRailHandle.setVisibility(View.GONE);topRailHandle.setTranslationZ(dp(48));
        scene.addView(topRailHandle,new FrameLayout.LayoutParams(dp(TopRailHandle.TOUCH_WIDTH_DP),dp(TopRailHandle.TOUCH_HEIGHT_DP),Gravity.TOP|Gravity.LEFT));
        powerOverlay=new PowerOverlayView(this,this::showMemory);
        powerOverlay.setVisibility(View.GONE);powerOverlay.setTranslationZ(dp(49));
        scene.addView(powerOverlay,new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.LEFT));
        addCard=new FrameLayout(this);
        addCardBackground=new GradientDrawable();addCardBackground.setColor(0x9616181d);addCardBackground.setCornerRadius(dp(18));
        addCardBackground.setStroke(Math.max(1,dp(1)),0x44ffffff,dp(6),dp(4));addCard.setBackground(addCardBackground);
        addBadge=new FrameLayout(this);addBadgeBackground=WorkbenchUi.shape(this,0x24ffffff,20);addBadge.setBackground(addBadgeBackground);
        addBadgeIcon=WorkbenchUi.icon(this,WorkbenchIcon.Kind.PLUS,WorkbenchUi.ACCENT);
        addBadge.addView(addBadgeIcon,new FrameLayout.LayoutParams(dp(20),dp(20),Gravity.CENTER));
        addCard.addView(addBadge,new FrameLayout.LayoutParams(dp(38),dp(38),Gravity.CENTER));
        addCard.setContentDescription("添加应用卡片");addCard.setOnClickListener(v->pickApp());
        addCard.setOnTouchListener((v,e)->{handleRailTouch(null,e,true);return true;});
        addCard.setVisibility(View.INVISIBLE);
        scene.addView(addCard,new FrameLayout.LayoutParams(dp(140),dp(100)));addCard.setTranslationZ(dp(4));
        parallelDividers=new ParallelDividers(this,new ParallelDividers.Listener(){
            public boolean begin(Axis axis){return beginParallelResize(axis);}
            public void move(Axis axis,float coordinate){previewParallelResize(axis,coordinate);}
            public void end(boolean commit){finishParallelResize(commit);}
            public void step(Axis axis,int direction){
                if(!resizing&&canResizeParallel()){
                    float next=parallelLayout(false).constrainedFraction(axis,presentation.parallelFraction(axis)+direction*.02f);
                    applyParallelFraction(axis,next,true);
                }
            }
            public void reset(Axis axis){
                if(!resizing&&canResizeParallel()){
                    ParallelLayout current=parallelLayout(false);
                    applyParallelFraction(axis,ParallelLayout.defaultFraction(current.preset(),axis),true);
                }
            }
        });
        scene.addView(parallelDividers,new FrameLayout.LayoutParams(-1,-1));parallelDividers.setTranslationZ(dp(48));
        restoreButton=WorkbenchUi.button(this,"菜单",false);restoreButton.setTextSize(12);restoreButton.setContentDescription("显示工作台菜单");
        restoreButton.setBackground(WorkbenchUi.glass(this,22));restoreButton.setPadding(0,0,0,0);
        restoreButton.setStateListAnimator(null);restoreButton.setElevation(dp(40));
        restoreButton.setOnClickListener(v->windowMenu());
        restoreButton.setVisibility(View.GONE);restoreButton.setTranslationZ(dp(60));
        FrameLayout.LayoutParams restoreLayout=new FrameLayout.LayoutParams(dp(64),dp(44),Gravity.BOTTOM|Gravity.LEFT);restoreLayout.bottomMargin=dp(8);restoreLayout.leftMargin=dp(8);scene.addView(restoreButton,restoreLayout);
        parallelTools=new ParallelDockHandle(this,()->setParallelControlsVisible(true));
        parallelTools.setTranslationZ(dp(60));parallelTools.setVisibility(View.GONE);
        FrameLayout.LayoutParams parallelToolsLayout=new FrameLayout.LayoutParams(dp(40),dp(40),Gravity.BOTTOM|Gravity.LEFT);
        parallelToolsLayout.leftMargin=dp(12);parallelToolsLayout.bottomMargin=dp(12);
        scene.addView(parallelTools,parallelToolsLayout);
        parallelWindowControls=new ParallelWindowControls(this,new ParallelWindowControls.Actions(){
            public void menu(String cardId,View anchor){showParallelTileMenu(cardId,anchor);}
            public void dragStart(String cardId,float rawX,float rawY){beginParallelTileDrag(cardId,rawX,rawY);}
            public void dragMove(float rawX,float rawY){moveParallelTileDrag(rawX,rawY);}
            public void dragEnd(float rawX,float rawY,boolean commit){endParallelTileDrag(rawX,rawY,commit);}
        });
        scene.addView(parallelWindowControls,new FrameLayout.LayoutParams(-1,-1));parallelWindowControls.setTranslationZ(dp(49));
        parallelEdgeGesture=new ParallelEdgeGesture(scene,()->setParallelControlsVisible(true),this::previewParallelEdge);
        scene.setOnApplyWindowInsetsListener((v,insets)->{positionRestore(insets);return insets;});
        scene.setOnTouchListener((v,e)->{
            if(parallelMode()||railHidden())return false;
            AppWindow fallback=null;
            if(e.getActionMasked()==MotionEvent.ACTION_DOWN){
                float x=e.getX(),y=e.getY();
                if(topRail()){
                    if(x<railLeft()||x>railRight()||y<railTop()||y>railBottom()+dp(12))return false;
                }else if((style.railRight?x<scene.getWidth()-railWidth()-dp(20):x>railWidth()+dp(20))||y<railTop()||y>railBottom())return false;
                fallback=sideWindowAt(x,y);
            }
            return handleRailTouch(fallback,e);
        });
        scene.setOnDragListener((v,event)->handleDockDrag(event));
        // System-bar visibility changes the scene, not the application's logical canvas.
        scene.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(r-l!=or-ol||b-t!=ob-ot){
                if(!started&&draft!=null&&service!=null&&backdropHost.isSceneReady()){relayout();connect();}
                else relayout();
            }
        });
        backGesture=new StageBackGesture(this,scene,this::backFromGesture,()->{for(AppWindow w:windows)w.cancelTouch();},
                ()->ending||resizing||externalPicker,
                event->{if(BuildConfig.DEBUG)getSharedPreferences("workspace",MODE_PRIVATE).edit().putString("last_back_event",event).apply();});
        BridgeState.add(bridgeListener);
        persistence.library(library->{
            if(ending||isFinishing()||isDestroyed())return;
            WorkspaceDefinition definition=library.current;
            portraitChoices=library.portraitChoices;
            displayProfiles=library.displayProfiles;
            try{draft=new WorkspaceDraft(definition);}catch(IllegalArgumentException error){configurationFailed(error.getMessage());return;}
            slots.bind(draft);lastQueuedDraft=definition;style=definition.style;initial=draft.targets();
            applyLoadedMenuPreferences(library.menuPreferences);
            background.apply(this,backdropHost,style);
            relayout();connect();
        },this::configurationFailed);
        loadParallelLayoutPrefs();
        dockCatalog=new DockCatalog(this);dock=new StageDock(this,
                ()->{if(parallelMode())applyAppearance(style,false);},this::windowMenu,
                ()->showParallelLayoutPicker(dock.parallelLayoutAnchor()));
        dockPopover=new DockPopover(backdropHost.scene,this::updateDockHold);
        dockFolders=new DockFolderEditor(this,()->draft.snapshot().options,this::updateOptions,
                this::showWorkbenchDialog,this::dockAppLabel,this::recentAppsForPicker);
        dock.setPressChanged(this::updateDockHold);
        dock.setBeforeDrag(dockPopover::dismiss);
        dock.setDragListener(new StageDock.DragListener(){
            @Override public boolean onStart(StageDock.Item item,View anchor,float rawX,float rawY){return beginDockDrag(item,anchor,rawX,rawY);}
            @Override public void onMove(float rawX,float rawY){moveDockDrag(rawX,rawY);}
            @Override public void onEnd(float rawX,float rawY,boolean commit){endDockDrag(rawX,rawY,commit);}
        });
        FrameLayout.LayoutParams dockParams=new FrameLayout.LayoutParams(-2,dock.heightPx(),Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        dockParams.bottomMargin=dp(StageLayout.DOCK_INSET_DP)-dockParams.height;
        dockParams.leftMargin=dockParams.rightMargin=dp(24);
        dock.setVisibility(View.INVISIBLE);
        scene.addView(dock,dockParams);dock.setTranslationZ(dp(65));
        dockDragOverlay=new DockDragOverlay(this);
        scene.addView(dockDragOverlay,new FrameLayout.LayoutParams(-1,-1));dockDragOverlay.setTranslationZ(dp(75));
        refreshDock();
        splitDivider=new SplitDivider(this,new SplitDivider.Actions(){
            public void begin(WorkspaceCard card){
                liveReflow=false;
                splitCommitting=splitCommitting&&sameSplitPreview(card);
                splitPreview=card;
                for(AppWindow w:windows)w.cancelTouch();
                focusPicker();refreshDock();
            }
            public void preview(WorkspaceCard card,List<Float> weights){splitPreview=card.withSplit(weights,card.axis);arrange(false);}
            public void end(WorkspaceCard card,List<Float> weights,boolean commit){
                AppWindow w=primary();WorkspaceCard current=w==null?null:slots.card(w.id);
                if(commit&&current!=null&&current.id.equals(card.id)&&current.weights.equals(card.weights)&&!weights.equals(card.weights)){
                    slots.splitOptions(weights,card.axis);
                    splitCommitting=true;splitPreview=slots.card(w.id);
                    groupChanged();
                }else{
                    // A later canceled drag returns to the most recent saved split. It can
                    // still be using the last matched pixels while a static window catches up.
                    if(splitCommitting&&sameSplitPreview(current)){
                        splitPreview=current;
                        finishSplitPreview();
                    }else{
                        splitCommitting=false;splitPreview=null;
                    }
                    arrange(true);focusCurrent();
                }
                refreshDock();
            }
            public void edit(WorkspaceCard card,int boundary,boolean horizontal,View anchor){splitWindowActions(card,boundary,horizontal,anchor);}
        });
        scene.addView(splitDivider,new FrameLayout.LayoutParams(-1,-1));splitDivider.setTranslationZ(dp(50));splitDivider.setVisibility(View.GONE);
        Button revealDock=WorkbenchUi.button(this,"显示 Dock",false);revealDock.setTextSize(12);revealDock.setPadding(0,0,0,0);revealDock.setMinHeight(0);revealDock.setMinimumHeight(0);revealDock.setIncludeFontPadding(false);dockReveal=revealDock;dockReveal.setOnClickListener(v->dockVisibility.reveal());
        FrameLayout.LayoutParams revealDockParams=new FrameLayout.LayoutParams(dp(112),dp(32),Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);revealDockParams.bottomMargin=dp(6);scene.addView(dockReveal,revealDockParams);dockReveal.setTranslationZ(dp(66));dockReveal.setVisibility(View.GONE);
        dock.setOnTouchListener((v,e)->{if(!parallelMode())dockVisibility.interact();return false;});
        touchGestures=new StageTouchGestures(getResources().getDisplayMetrics().density,()->!touchGesturesEnabled||ending||paused||externalPicker||dockPopover.isShowing()||activeDialog!=null&&activeDialog.isShowing(),()->{for(AppWindow w:windows)w.cancelTouch();},command->{
            if(command==MultitouchGesture.NEXT)cycleWindow(false);else if(command==MultitouchGesture.PREVIOUS)cycleWindow(true);else if(command==MultitouchGesture.HOME)moveTaskToBack(true);
        });
        packageEvents=new PackageEvents(this,this::packageChanged);StageValidation.attach(this);ParityValidation.attach(this);TabletValidation.attach(this);SplitValidation.attach(this);DockValidation.attach(this);WindowCloseValidation.attach(this);RailMergeValidation.attach(this);
    }
    private void onSceneBoundsSettled(){
        if(ending)return;
        if(!started&&draft!=null&&service!=null&&backdropHost.isSceneReady()){relayout();connect();}
    }
    private void connect(){
        if(ending)return;
        IWorkbenchService connected=BridgeState.service();
        if(connected==null||started&&service.asBinder()!=connected.asBinder()){
            notice("服务已断开 · 返回 App 后重新激活");
            if(started){Toast.makeText(this,"连接已断开，应用已交还系统，请重新激活",Toast.LENGTH_LONG).show();leave();}
            return;
        }
        if(service!=connected){focusGate.invalidate();inputStatusVerified=false;}
        service=connected;checkInputStatus();
        registerExitCallback();
        if(draft==null)return;
        if(!started&&!backdropHost.isSceneReady()){scene.post(this::connect);return;}
        if(!started){started=true;restoring=true;
            lastSceneWidth=scene.getWidth();lastSceneHeight=scene.getHeight();
            try{if(initial!=null)for(AppTarget c:initial)addTarget(c);}finally{restoring=false;}
            loadDockRecents();arrange(false);changed();
            if(windows.isEmpty())pickApp();}
        flushPendingImeCompatResize();
    }
    private void addApp(String component){
        addApp(component,0,null);
    }
    private void addApp(String component,String targetCardId){
        addApp(component,0,targetCardId);
    }
    private void addApp(String component,int userId,String targetCardId){
        AppTarget requested=new AppTarget(component,userId);
        for(AppWindow w:windows)if(w.userId==userId&&w.packageName.equals(requested.packageName)){selectFromPicker(w,targetCardId);return;}
        if(parallelMode()&&targetCardId==null&&parallelTiles.needsReplacementTarget(component)){
            showParallelSlotPicker(null,component,userId);return;
        }
        AppWindow added=addTarget(requested);
        if(added!=null){if(!parallelMode())slots.select(added.id);selectFromPicker(added,targetCardId);}
    }
    private void selectFromPicker(AppWindow w,String targetCardId){
        if(parallelMode()){
            WorkspaceCard card=slots.card(w.id);
            if(targetCardId==null&&card!=null&&parallelTiles.needsReplacementTarget(card.id)){
                showParallelSlotPicker(w,null);return;
            }
            requestParallelSelection(w,targetCardId);
        }
        else select(w);
    }
    private void showParallelSlotPicker(AppWindow existing,String component){
        showParallelSlotPicker(existing,component,0);
    }
    private void showParallelSlotPicker(AppWindow existing,String component,int userId){
        String incoming=existing!=null?cardName(existing):dockAppLabel(component);
        setParallelControlsVisible(false);
        parallelWindowControls.startSlotPick(incoming,target->{
            previewParallelEdge(0);
            if(existing!=null)selectFromPicker(existing,target);else addApp(component,userId,target);
        },()->previewParallelEdge(0));
        previewParallelEdge(0);
    }
    private AppWindow parallelWindowForCard(String cardId){
        for(AppWindow w:windows){WorkspaceCard c=slots.card(w.id);if(c!=null&&c.id.equals(cardId))return w;}
        return null;
    }
    private void showParallelTileMenu(String cardId,View anchor){
        AppWindow w=parallelWindowForCard(cardId);if(w==null)return;
        String title=cardName(w);
        WorkbenchDialog d=new WorkbenchDialog(this,title,"格位操作",300).anchoredTo(anchor).panelSurface();
        d.row(WorkbenchIcon.Kind.FULLSCREEN,"放大查看","切回工作台并聚焦此应用",false,false,()->{
            slots.select(w.id);applyAppearance(style,false);
        });
        d.row(WorkbenchIcon.Kind.SWITCH_MODE,"替换此格应用","选择新应用放入当前格位",false,false,()->pickApp(cardId));
        if(parallelTiles.size()>=2)d.row(WorkbenchIcon.Kind.LAYOUT_GRID,"切换布局","选择 2 / 3 / 4 窗排列方式",true,false,()->showParallelLayoutPicker(anchor));
        d.row(WorkbenchIcon.Kind.CLOSE,"关闭此窗口","移出该应用，保留其他格位",false,true,()->closeParallelCard(cardId));
        showWorkbenchDialog(d);
    }
    private void beginParallelTileDrag(String cardId,float rawX,float rawY){
        AppWindow w=parallelWindowForCard(cardId);
        if(w==null||!parallelMode()||resizing||scene.getWidth()==0)return;
        for(AppWindow item:windows)item.cancelTouch();
        ParallelLayout geometry=parallelLayout(false);
        StageLayout.Bounds origin=windowTarget(w,geometry);
        if(origin==null)return;
        parallelDragWindow=w;
        parallelDragCardId=cardId;
        parallelDragStartX=rawX;
        parallelDragStartY=rawY;
        parallelDragOrigin=origin;
        parallelDropSourceId=cardId;
        dockDragging=true;
        setParallelControlsVisible(false);
        w.setTranslationZ(dp(52));
        w.setAlpha(.94f);
        moveParallelTileDrag(rawX,rawY);
    }
    private void moveParallelTileDrag(float rawX,float rawY){
        AppWindow w=parallelDragWindow;
        if(w==null||parallelDragOrigin==null)return;
        float scale=.92f;
        float scaledW=parallelDragOrigin.width()*scale,scaledH=parallelDragOrigin.height()*scale;
        float insetX=(parallelDragOrigin.width()-scaledW)/2f,insetY=(parallelDragOrigin.height()-scaledH)/2f;
        float dx=rawX-parallelDragStartX,dy=rawY-parallelDragStartY;
        w.x.snap(parallelDragOrigin.left+insetX+dx);
        w.y.snap(parallelDragOrigin.top+insetY+dy);
        w.width.snap(scaledW);
        w.height.snap(scaledH);
        applyParallelWindowPose(w);
        scene.getLocationOnScreen(controlLocation);
        float sx=rawX-controlLocation[0],sy=rawY-controlLocation[1];
        String target=parallelDropCardAt(sx,sy);
        if(target!=null&&target.equals(parallelDragCardId))target=null;
        setParallelDropTarget(target);
    }
    private void endParallelTileDrag(float rawX,float rawY,boolean commit){
        AppWindow w=parallelDragWindow;
        String sourceCardId=parallelDragCardId;
        String destination=parallelDropTarget;
        parallelDragWindow=null;
        parallelDragCardId=null;
        parallelDragOrigin=null;
        parallelDropSourceId=null;
        dockDragging=false;
        activeDockDragItem=null;
        if(dock!=null)dock.setDragHidden(false);
        if(dockDragOverlay!=null)dockDragOverlay.clearImmediate();
        setParallelDropTarget(null);
        if(w!=null)w.setAlpha(1f);
        if(commit&&sourceCardId!=null&&destination!=null&&!destination.equals(sourceCardId)
                &&parallelTiles.place(sourceCardId,destination)){
            liveReflow=true;
            layoutDirty=true;
            relayout(true);
            return;
        }
        arrange(true);
    }
    private List<String> parallelSlotNames(){
        List<String> names=new ArrayList<>();
        for(String cardId:parallelTiles.visibleCardIds()){
            String title=cardId;for(AppWindow w:windows)if(slots.card(w.id).id.equals(cardId)){title=cardName(w);break;}
            names.add(title);
        }
        return names;
    }
    private AppWindow addTarget(AppTarget target){
        String component=target.component;
        ComponentName name=ComponentName.unflattenFromString(component);if(name==null||name.getPackageName().equals(getPackageName()))return null;
        for(AppWindow w:windows)if(w.windowId.equals(target.id)){select(w);return null;}
        PackageManager packages=getPackageManager();
        ActivityInfo info=AppLaunchEntries.find(packages,name);
        String label=info==null?name.getPackageName()+" · 暂不可用":AppLaunchEntries.label(packages,info);
        AppWindow w=new AppWindow(nextId++,target,label,info);windows.add(w);draft.addInstance(target);slots.add(w.id,target);
        if(parallelMode()){syncParallelTiles();layoutDirty=true;}
        resizeSurface(w,false,presentation.workspaceFullscreen());
        w.available=info!=null||target.userId!=0;scene.addView(w,new FrameLayout.LayoutParams(w.canvasWidth,w.canvasHeight));
        scene.addView(w.badge,new FrameLayout.LayoutParams(dp(30),dp(30)));
        scene.addView(w.chrome,new FrameLayout.LayoutParams(1,1));
        if(info!=null){
            int generation=w.metadataGeneration;
            icons.execute(()->{
                Drawable icon=loadAppIcon(info);
                main.post(()->{if(!ending&&!w.removed&&generation==w.metadataGeneration&&icon!=null){
                    w.badge.icon.setImageDrawable(icon);w.cover.icon(icon);refreshDock();
                }});
            });
        }
        if(!restoring){arrange(true);changed();}
        return w;
    }
    private final class AppWindow extends FrameLayout implements TextureView.SurfaceTextureListener {
        final int id,userId;final String component,windowId,packageName;String name;final boolean additionalInstance;TextureView texture;final StageLoadingView cover;final RailAppBadge badge;final WindowChrome chrome;
        SurfaceTexture activeSurface;
        int canvasWidth=logicalWidth,canvasHeight=logicalHeight,canvasDensity=density;
        int bufferEdge,plannedBufferEdge,canvasRevision;
        boolean qualityChosen,nativePixels;
        final PortraitCompatibility.Window portraitLayout=new PortraitCompatibility.Window();
        AppCapabilitySignals capabilitySignals;
        AppDisplayProfile displayProfile=AppDisplayProfile.DEFAULT;
        ViewportPlanner.Shape plannedShape=ViewportPlanner.Shape.FULL_PANE;
        AppCapabilityProfiler.Tier appTier=AppCapabilityProfiler.Tier.UNIVERSAL_ADAPTIVE;
        PortraitChoice portraitChoice;
        long portraitProbedAt;
        int portraitInputGeneration;
        boolean portraitSourceValid,portraitChoiceChanged,explicitDensityChange,portraitCanvas,portraitFullscreenHintDismissed;
        boolean plannedIgnoreRestrictions,openedIgnoreRestrictions,expandHintDismissed;
        boolean portraitImeKnown,portraitImeVisible;
        int requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        CanvasSize requestedCanvas;
        CanvasUpdate inputResize;
        boolean fullscreenCanvasFailed,canvasStale;
        ImageView fullscreenPreview;
        CanvasUpdate fullscreenPreviewUpdate;
        long fullscreenPreviewAfter;
        RailFramePreview railPreview;
        long railPreviewAfter;
        int railPreviewGeneration;
        boolean railPreviewHeldForResize,railPreviewClearPosted;
        final CanvasCommitQueue canvasCommits=new CanvasCommitQueue();
        final RailActivityPolicy.FrameGate pauseFrameGate=new RailActivityPolicy.FrameGate();
        final RailActivityPolicy.EscapeGuard pauseEscapeGuard=new RailActivityPolicy.EscapeGuard();
        final StageMotion x=new StageMotion(0),y=new StageMotion(0),width=new StageMotion(0),height=new StageMotion(0),sweep=new StageMotion(0),sweepY=new StageMotion(0),tilt=new StageMotion(0);
        final float[] badgeAnchor=new float[2];
        final StageCardPose pose=new StageCardPose();
        final android.graphics.Rect cachedClip=new android.graphics.Rect();
        final android.graphics.Path outlinePath=new android.graphics.Path();
        final android.graphics.Matrix contentCropMatrix=new android.graphics.Matrix();
        float cropScaleX=1f,cropScaleY=1f,cropTranslateX=0f,cropTranslateY=0f;
        boolean cropApplied,cropOpaque=true,textureOpaque=true,postReclaimPending,sawDeferredZeroTimestampFrame;
        long minValidFrameNanos,lastFrameTimestampNanos,postReclaimFrameAfterNanos;
        int backingProtectionGeneration;
        int display=-1,frames,metadataGeneration,outlineWidth,outlineHeight;float outlineRadiusX=-1f,outlineRadiusY=-1f;boolean outlineUsedPath,clipApplied,available=true,requested,launchAuthorized,ready,touching,removed,failed,closing,retrying,railDragging,activityPaused,parallelHidden,reflowAfterOpen;MotionEvent lastTouch;long lastTouchSnapshotAt;
        void syncTextureOpacity(){
            if(texture==null)return;
            boolean coverVisible=cover!=null&&cover.getVisibility()==View.VISIBLE;
            boolean desired=StageReenterPolicy.shouldUseOpaqueTexture(
                    cropOpaque,ready,frames,coverVisible,
                    stageBackgroundPrepared||stageSurfacesParked,
                    stageReclaimPending||stageReclaimRunning||stageSurfaceResumePending,
                    postReclaimPending);
            if(textureOpaque!=desired){
                textureOpaque=desired;
                texture.setOpaque(desired);
            }
        }
        void markPostReclaimPending(long frameAfterNanos){
            if(activityPaused||removed||closing)return;
            if(StageReenterPolicy.isVerifiedPostThresholdFrame(lastFrameTimestampNanos,frameAfterNanos)){
                postReclaimPending=false;postReclaimFrameAfterNanos=0L;backingProtectionGeneration++;
                syncTextureOpacity();
                return;
            }
            postReclaimPending=true;
            postReclaimFrameAfterNanos=frameAfterNanos;
            int generation=++backingProtectionGeneration;
            syncTextureOpacity();
            main.postDelayed(()->{
                if(ending||removed||generation!=backingProtectionGeneration)return;
                postReclaimPending=false;
                postReclaimFrameAfterNanos=0L;
                syncTextureOpacity();
            },StageReenterPolicy.POST_RECLAIM_OPAQUE_FALLBACK_MS);
        }
        void syncContentCrop(boolean allowCrop,float targetWidth,float targetHeight){
            StageLayout.CoverCrop crop=allowCrop
                    ?StageLayout.coverCrop(targetWidth,targetHeight,canvasWidth,canvasHeight)
                    :StageLayout.CoverCrop.IDENTITY;
            if(crop.isIdentity()){
                if(cropApplied){
                    cropApplied=false;cropScaleX=1f;cropScaleY=1f;cropTranslateX=0f;cropTranslateY=0f;
                    if(!cropOpaque){cropOpaque=true;syncTextureOpacity();}
                    texture.setTransform(null);
                    applyRailPreviewCrop();
                }
                return;
            }
            if(cropApplied&&cropOpaque==crop.opaque
                    &&Math.abs(cropScaleX-crop.scaleX)<=.002f
                    &&Math.abs(cropScaleY-crop.scaleY)<=.002f
                    &&Math.abs(cropTranslateX-crop.translateX)<=.5f
                    &&Math.abs(cropTranslateY-crop.translateY)<=.5f){
                applyRailPreviewCrop();
                return;
            }
            cropApplied=true;cropScaleX=crop.scaleX;cropScaleY=crop.scaleY;
            cropTranslateX=crop.translateX;cropTranslateY=crop.translateY;
            if(cropOpaque!=crop.opaque){cropOpaque=crop.opaque;syncTextureOpacity();}
            contentCropMatrix.setScale(cropScaleX,cropScaleY);
            contentCropMatrix.postTranslate(cropTranslateX,cropTranslateY);
            texture.setTransform(contentCropMatrix);
            applyRailPreviewCrop();
        }
        void applyRailPreviewCrop(){
            if(railPreview==null)return;
            railPreview.setPivotX(0f);railPreview.setPivotY(0f);
            railPreview.setScaleX(cropScaleX);railPreview.setScaleY(cropScaleY);
            railPreview.setTranslationX(cropTranslateX);railPreview.setTranslationY(cropTranslateY);
        }
        void syncClipBounds(boolean active,int left,int top,int right,int bottom){
            if(!active){
                if(clipApplied){clipApplied=false;setClipBounds(null);}
                return;
            }
            if(clipApplied&&cachedClip.left==left&&cachedClip.top==top&&cachedClip.right==right&&cachedClip.bottom==bottom)return;
            cachedClip.set(left,top,right,bottom);
            clipApplied=true;
            setClipBounds(cachedClip);
        }
        float effectiveCornerRadiusPx(){
            boolean primaryCard=slots.primaryCard(id);
            float radius=dp(StagePresentation.cardCornerRadiusDp(
                    parallelMode(),presentation.immersive(),primaryCard,portraitImeVisible&&bufferEdge==0));
            if(!primaryCard&&!parallelMode()){
                float shownMin=Math.min(canvasWidth*Math.max(.05f,getScaleX()),canvasHeight*Math.max(.05f,getScaleY()));
                radius=Math.min(radius,shownMin*.28f);
            }
            return radius;
        }
        float effectiveOutlineRadiusX(){
            return Math.min(canvasWidth*.5f,effectiveCornerRadiusPx()/Math.max(.05f,getScaleX()));
        }
        float effectiveOutlineRadiusY(){
            return Math.min(canvasHeight*.5f,effectiveCornerRadiusPx()/Math.max(.05f,getScaleY()));
        }
        boolean shouldUseAnisotropicOutlinePath(float rx,float ry){
            if(frameMoving||animating||railDragging||trackingRail)return false;
            float max=Math.max(rx,ry);
            return max>0f&&Math.abs(rx-ry)>max*.05f;
        }
        void syncOutline(){
            float rx=effectiveOutlineRadiusX(),ry=effectiveOutlineRadiusY();
            boolean usePath=shouldUseAnisotropicOutlinePath(rx,ry);
            float storedX=usePath?rx:(float)Math.sqrt(rx*ry);
            float storedY=usePath?ry:storedX;
            float tolerance=usePath?.5f:1f;
            if(outlineWidth==canvasWidth&&outlineHeight==canvasHeight&&outlineUsedPath==usePath
                    &&Math.abs(outlineRadiusX-storedX)<=tolerance&&Math.abs(outlineRadiusY-storedY)<=tolerance)return;
            outlineWidth=canvasWidth;outlineHeight=canvasHeight;outlineUsedPath=usePath;
            outlineRadiusX=storedX;outlineRadiusY=storedY;
            invalidateOutline();
        }
        AppWindow(int id,AppTarget target,String name,ActivityInfo resolvedInfo){
            super(StageActivity.this);this.id=id;this.userId=target.userId;this.component=target.component;this.windowId=target.id;this.additionalInstance=target.additionalInstance();this.name=name+(userId!=0?" · 分身":"")+(additionalInstance?" · 新窗口":"");
            packageName=target.packageName;
            capabilitySignals=metadataReader.read(component,userId,resolvedInfo);
            displayProfile=displayProfiles.getOrDefault(packageName,AppDisplayProfile.DEFAULT);
            portraitChoice=displayProfile.toPortraitChoice();
            setPivotX(0);setPivotY(0);setClipToOutline(true);setBackgroundColor(Color.rgb(39,48,61));
            setOutlineProvider(new ViewOutlineProvider(){@Override public void getOutline(View v,Outline o){
                float rx=effectiveOutlineRadiusX(),ry=effectiveOutlineRadiusY();
                if(!shouldUseAnisotropicOutlinePath(rx,ry)){
                    o.setRoundRect(0,0,canvasWidth,canvasHeight,(float)Math.sqrt(rx*ry));
                }else{
                    outlinePath.rewind();
                    outlinePath.addRoundRect(0f,0f,canvasWidth,canvasHeight,rx,ry,android.graphics.Path.Direction.CW);
                    o.setPath(outlinePath);
                }
                o.setAlpha(0f);}});
            texture=new TextureView(StageActivity.this);texture.setOpaque(false);textureOpaque=false;texture.setSurfaceTextureListener(this);
            addView(texture,new FrameLayout.LayoutParams(-1,-1));
            cover=new StageLoadingView(StageActivity.this,name);addView(cover,new FrameLayout.LayoutParams(-1,-1));
            badge=new RailAppBadge(StageActivity.this);badge.describe(name,1);badge.setOnClickListener(v->select(this));badge.setOnTouchListener((v,e)->handleRailTouch(this,e));
            chrome=new WindowChrome(StageActivity.this,name,new WindowChrome.Actions(){
                public void focus(){select(AppWindow.this);}public void close(){remove(AppWindow.this);}
                public void drag(MotionEvent event,boolean resize){dragWindow(AppWindow.this,event,resize);}
            });chrome.setVisibility(View.GONE);
            setOnGenericMotionListener((v,e)->genericMotion(AppWindow.this,e));
            setOnHoverListener((v,e)->genericMotion(AppWindow.this,e));
            setContentDescription("应用窗口："+name);setOnClickListener(v->select(this));setOnTouchListener((v,event)->handleTouch(this,event));
        }
        @Override public boolean dispatchTouchEvent(MotionEvent e){
            return super.dispatchTouchEvent(e);
        }
        LoadRequest load;
        @Override public void onSurfaceTextureAvailable(SurfaceTexture st,int width,int height){
            activeSurface=st;frames=0;lastFrameTimestampNanos=0L;minValidFrameNanos=0L;postReclaimPending=false;postReclaimFrameAfterNanos=0L;sawDeferredZeroTimestampFrame=false;backingProtectionGeneration++;pauseFrameGate.reset();
            syncTextureOpacity();
            st.setDefaultBufferSize(bufferEdge>0?bufferEdge:canvasWidth,bufferEdge>0?bufferEdge:canvasHeight);if(service==null||ending)return;
            if(load!=null){loads.cancel(load,android.os.SystemClock.uptimeMillis());load=null;}
            boolean autoLoad=shouldAutoLoad(this);
            if(!autoLoad){
                cover.showStatus(RailLazyLoadPolicy.waitingStatus(available,false));
                return;
            }
            launchAuthorized=true;
            load=new LoadRequest(this,st);loads.add(load);
            if(slots.primary()==id||pendingSelection==id||parallelSelection!=null&&parallelSelection.window()==this)loads.prioritize(load);
            cover.showStatus(RailLazyLoadPolicy.waitingStatus(available,true));scheduleLoads();
        }
        void showFrame(){
            boolean loadInFlight=load!=null&&!load.opened;
            boolean surfaceFailed=!stageSurfaceFailures.isEmpty()&&stageSurfaceFailures.contains(display);
            if(StageReenterPolicy.canRevealCover(cover.getVisibility()==View.VISIBLE,ready,loadInFlight,
                    frames,resizing,requestedCanvas!=null,surfaceFailed)){
                cover.reveal(this::syncTextureOpacity);
            }
            syncTextureOpacity();
        }
        @Override public void onSurfaceTextureUpdated(SurfaceTexture st){
            if(st!=activeSurface)return;
            long timestamp=st.getTimestamp();
            if(StageReenterPolicy.isDeferredZeroTimestampFrame(requested,display,timestamp,minValidFrameNanos)){
                sawDeferredZeroTimestampFrame=true;
                return;
            }
            if(!StageReenterPolicy.acceptsFrame(requested,display,timestamp,minValidFrameNanos))return;
            sawDeferredZeroTimestampFrame=false;
            lastFrameTimestampNanos=timestamp;
            if(StageReenterPolicy.shouldClearPostReclaimOnFrame(postReclaimPending,timestamp,postReclaimFrameAfterNanos)){
                postReclaimPending=false;postReclaimFrameAfterNanos=0L;backingProtectionGeneration++;
            }
            if(load!=null&&!load.opened){
                frames=Math.max(frames,1);
                return;
            }
            if(ready&&minValidFrameNanos!=0L)minValidFrameNanos=0L;
            frames++;
            backdropHost.scene.invalidateFolderBackdrop();
            if(refreshRatePolicy.maxRefreshRate()>0f&&(++totalLiveFrames&7L)==0L)noteLiveFrameRate();
            boolean pauseFrameArrived=pauseFrameGate.onFrame(frames);
            commitCanvasFrame();
            revealFullscreenFrame();
            revealRailFrame();
            if(frames==1){
                android.util.Log.i("WorkbenchLoad","FRAME id="+id+" "+component);
                if(!paused&&!stopped&&!ending){
                    main.removeCallbacks(portraitTick);
                    main.postDelayed(portraitTick,PORTRAIT_PROBE_INTERVAL_MS);
                }
            }
            if(load!=null){
                loads.frame(load,android.os.SystemClock.uptimeMillis());
                if(ready)load=null;
                scheduleLoads();
            }
            showFrame();
            if(frames==1||pauseFrameArrived){
                // TextureView delivers this callback while drawing. Capture afterwards.
                main.post(StageActivity.this::syncRailActivity);
            }else if(activityPaused&&!railActivity.effectiveKeepActive()&&!slots.primaryCard(id)
                    &&!railPreviewHeldForResize&&railActivityCalls==0&&!paused&&!stopped&&!ending
                    &&display>0&&pauseEscapeGuard.onFrame(android.os.SystemClock.uptimeMillis())){
                main.post(()->reapplyPausedRailWindow(AppWindow.this));
            }
        }
        boolean retainRailFrame(){
            if(railPreview!=null&&!railPreviewClearPosted&&(railPreviewAfter==0||railPreviewHeldForResize))return true;
            RailFramePreview frame=RailFramePreview.capture(texture,canvasWidth,canvasHeight);
            if(frame==null){
                android.util.Log.w("WorkbenchScene","RAIL_PREVIEW_UNAVAILABLE id="+id+" display="+display+" pkg="+packageName);
                return false;
            }
            clearRailFrame();
            railPreview=frame;
            addView(frame,indexOfChild(cover),new FrameLayout.LayoutParams(-1,-1));
            return true;
        }
        void awaitRailFrame(long frameAfter){
            if(railPreview==null)return;
            railPreviewGeneration++;
            railPreviewClearPosted=false;
            railPreviewHeldForResize=false;
            railPreviewAfter=frameAfter;
            revealRailFrame();
        }
        void resumeRailFrameForResize(long frameAfter){
            if(railPreview==null)return;
            // A temporary wake can submit a cleared buffer while the app changes orientation.
            // Keep the frame the user last saw if the card will return to its paused state.
            if(!railActivity.effectiveKeepActive()&&!slots.primaryCard(id)){
                railPreviewGeneration++;
                railPreviewClearPosted=false;
                railPreviewHeldForResize=true;
                railPreviewAfter=frameAfter;
            }else awaitRailFrame(frameAfter);
        }
        void revealRailFrame(){
            RailFramePreview preview=railPreview;long after=railPreviewAfter;
            if(preview==null||after<=0||railPreviewClearPosted||railPreviewHeldForResize||activeSurface==null||requestedCanvas!=null||activeSurface.getTimestamp()<after)return;
            railPreviewClearPosted=true;
            int generation=railPreviewGeneration;
            main.post(()->{if(railPreview==preview&&railPreviewGeneration==generation&&railPreviewAfter==after&&!railPreviewHeldForResize)clearRailFrame();});
        }
        void clearRailFrame(){
            railPreviewGeneration++;
            railPreviewClearPosted=false;
            if(railPreview!=null)removeView(railPreview);
            railPreview=null;railPreviewAfter=0;railPreviewHeldForResize=false;
        }
        void retainFullscreenFrame(CanvasUpdate update){
            if(fullscreenPreview==null&&frames>0&&texture.isAvailable()){
                float scale=Math.min(1f,960f/Math.max(canvasWidth,canvasHeight));
                Bitmap image=texture.getBitmap(Math.max(1,Math.round(canvasWidth*scale)),Math.max(1,Math.round(canvasHeight*scale)));
                if(image!=null){
                    fullscreenPreview=new ImageView(StageActivity.this);
                    fullscreenPreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    fullscreenPreview.setBackgroundColor(Color.rgb(39,48,61));
                    fullscreenPreview.setImageBitmap(image);
                    addView(fullscreenPreview,1,new FrameLayout.LayoutParams(-1,-1));
                }
            }
            if(fullscreenPreview!=null){fullscreenPreviewUpdate=update;fullscreenPreviewAfter=0;}
        }
        void revealFullscreenFrame(){
            if(fullscreenPreviewUpdate!=null&&requestedCanvas!=fullscreenPreviewUpdate.size&&activeSurface!=null
                    &&fullscreenPreviewAfter>0&&activeSurface.getTimestamp()>=fullscreenPreviewAfter)postClearFullscreenPreview();
        }
        void postClearFullscreenPreview(){
            CanvasUpdate update=fullscreenPreviewUpdate;
            if(update==null)return;
            fullscreenPreviewAfter=0;
            // TextureView delivers its frame callback while its parent is drawing its children.
            main.post(()->{if(fullscreenPreviewUpdate==update)clearFullscreenPreview();});
        }
        void clearFullscreenPreview(){
            if(fullscreenPreview==null)return;
            removeView(fullscreenPreview);
            fullscreenPreview.setImageDrawable(null);
            fullscreenPreview=null;fullscreenPreviewUpdate=null;
            if(!ending&&!removed){updateSplitDivider();syncRailActivity();}
        }
        void commitCanvasFrame(){
            if(canvasCommits.isEmpty()||activeSurface==null||frames==0||removed||ending||fullscreenMotion.waitingForLayout())return;
            CanvasSize size=canvasCommits.ready(activeSurface.getTimestamp());if(size==null)return;
            cancelTouch();
            layoutCanvas(size);
            if(requestedCanvas==size)requestedCanvas=null;
            if(inputResize!=null&&inputResize.fullscreenFrame&&inputResize.size==size)inputResize=null;
            // Retarget from the current pane as matching pixels and canvas dimensions arrive.
            boolean dragging=splitDivider.dragging()||parallelDividers.dragging();
            arrange(!dragging&&!paused&&!stopped);
            if(!dragging)applyFrame();
            showFrame();finishSplitPreview();
            main.post(StageActivity.this::syncRailActivity);
        }
        void layoutCanvas(CanvasSize size){
            applyCanvasSize(size);
            if(bufferEdge==0)measure(View.MeasureSpec.makeMeasureSpec(canvasWidth,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(canvasHeight,View.MeasureSpec.EXACTLY));
            layout(getLeft(),getTop(),getLeft()+canvasWidth,getTop()+canvasHeight);
        }
        void applyCanvasSize(CanvasSize size){
            fullscreenCanvasFailed=false;
            canvasWidth=size.width;canvasHeight=size.height;canvasDensity=size.density;
            portraitCanvas=size.portraitCompatibility;
            setLayoutParams(new FrameLayout.LayoutParams(canvasWidth,canvasHeight));sizeRenderTarget();
        }
        @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st,int w,int h){}
        void sizeRenderTarget(){
            FrameLayout.LayoutParams params=(FrameLayout.LayoutParams)texture.getLayoutParams();
            int edge=bufferEdge>0?bufferEdge:FrameLayout.LayoutParams.MATCH_PARENT;
            if(params.width!=edge||params.height!=edge)texture.setLayoutParams(new FrameLayout.LayoutParams(edge,edge));
            SurfaceTexture surface=texture.getSurfaceTexture();
            if(surface!=null)surface.setDefaultBufferSize(bufferEdge>0?bufferEdge:canvasWidth,bufferEdge>0?bufferEdge:canvasHeight);
        }
        @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st){if(st==activeSurface){if(load!=null){loads.cancel(load,android.os.SystemClock.uptimeMillis());load=null;}activeSurface=null;postClearFullscreenPreview();android.util.Log.i("WorkbenchScene","SURFACE_DESTROY "+name);cancelTouch();ready=false;frames=0;lastFrameTimestampNanos=0L;minValidFrameNanos=0L;postReclaimPending=false;postReclaimFrameAfterNanos=0L;sawDeferredZeroTimestampFrame=false;backingProtectionGeneration++;pauseFrameGate.reset();cover.showStatus("正在接续");syncTextureOpacity();}return true;}
        void renewRenderTarget(){
            // Some OEMs leave an off-screen consumer with a stale queue after canvas resize.
            // Replace only its render target, keeping the app task and display alive.
            cancelTouch();ready=false;frames=0;lastFrameTimestampNanos=0L;minValidFrameNanos=0L;postReclaimPending=false;postReclaimFrameAfterNanos=0L;sawDeferredZeroTimestampFrame=false;backingProtectionGeneration++;pauseFrameGate.reset();activeSurface=null;cover.showStatus("正在接续");
            removeView(texture);texture=new TextureView(StageActivity.this);texture.setOpaque(false);textureOpaque=false;texture.setSurfaceTextureListener(this);
            addView(texture,0,new FrameLayout.LayoutParams(bufferEdge>0?bufferEdge:-1,bufferEdge>0?bufferEdge:-1));
        }
        void cancelTouch(){
            if(touching&&lastTouch!=null){
                MotionEvent cancel=obtainCancelEvent(lastTouch);
                if(cancel!=null){forwardVerified(this,cancel);cancel.recycle();}
            }
            finishTouch();
        }
        void finishTouch(){
            touching=false;
            lastTouchSnapshotAt=0;
            if(lastTouch!=null){lastTouch.recycle();lastTouch=null;}
        }
    }
    private final class LoadRequest {
        final AppWindow window;final SurfaceTexture texture;int metadataGeneration;
        boolean reusedTask,opened;
        LoadRequest(AppWindow window,SurfaceTexture texture){this.window=window;this.texture=texture;}
        void start(){
            AppWindow w=window;
            if(ending||w.removed||w.activeSurface!=texture){loads.failed(this,android.os.SystemClock.uptimeMillis());return;}
            metadataGeneration=w.metadataGeneration;
            if(!w.available){
                w.failed=true;w.ready=false;w.launchAuthorized=false;
                pendingSelection=RailLazyLoadPolicy.clearPendingSelection(pendingSelection,w.id);
                if(w.load==this)w.load=null;
                w.cover.showStatus("应用暂不可用 · 配置已保留");failParallelSelection(w);loads.failed(this,SystemClock.uptimeMillis());syncRailActivity();return;
            }
            boolean rebind=w.requested;
            opened=false;
            w.failed=false;w.ready=false;
            if(!rebind&&w.display<0&&!w.qualityChosen)resizeSurface(w,false,presentation.workspaceFullscreen());
            w.requested=true;
            w.frames=0;w.lastFrameTimestampNanos=0L;w.minValidFrameNanos=System.nanoTime();w.postReclaimPending=false;w.postReclaimFrameAfterNanos=0L;w.sawDeferredZeroTimestampFrame=false;w.backingProtectionGeneration++;w.pauseFrameGate.reset();
            w.cover.showStatus("正在接续");w.syncTextureOpacity();
            Surface surface=new Surface(texture);IWorkbenchService remote=service;
            int width=w.canvasWidth,height=w.canvasHeight,dpi=w.canvasDensity,bufferEdge=w.plannedBufferEdge;
            boolean ignoreRestrictions=w.plannedIgnoreRestrictions;
            android.util.Log.i("WorkbenchLoad","START id="+w.id+" rebind="+rebind+" "+w.component);
            worker.execute(()->{
                Bundle response;
                try{
                    if(rebind)response=remote.rebindInstanceSurface(w.windowId,surface,session);
                    else response=openConfiguredLiveWindow(remote,w,surface,width,height,dpi,bufferEdge,ignoreRestrictions);
                }
                catch(Exception error){response=new Bundle();response.putString("detail",error.toString());}
                finally{surface.release();}
                Bundle result=response==null?Bundle.EMPTY:response;main.post(()->{
                    long now=android.os.SystemClock.uptimeMillis();
                    reusedTask = result.getBoolean("reusedTask");
                    long frameAfterNanos = result.getLong("frameAfterNanos", 0L);
                    if(result.getBoolean("success")){
                        opened=true;
                        int openedDisplayId=result.getInt("displayId");
                        if(w.activeSurface==texture){
                            if(frameAfterNanos>0L){
                                w.minValidFrameNanos=frameAfterNanos;
                                if(w.frames>0&&!StageReenterPolicy.acceptsFrame(true,openedDisplayId,w.lastFrameTimestampNanos,frameAfterNanos)){
                                    w.frames=0;
                                }
                                if(w.frames>0){w.minValidFrameNanos=0L;w.sawDeferredZeroTimestampFrame=false;}
                            }else{
                                w.minValidFrameNanos=0L;
                            }
                        }
                        loads.opened(this,now,reusedTask);
                        activityProbe.markActive(now);
                        if(w.activeSurface==texture&&w.frames>0){
                            w.pauseFrameGate.onFrame(w.frames);
                            loads.frame(this,now);
                            if(w.load==this)w.load=null;
                            main.post(StageActivity.this::syncRailActivity);
                        }else if(w.activeSurface==texture&&w.sawDeferredZeroTimestampFrame){
                            main.postDelayed(()->{
                                if(ending||w.removed||w.activeSurface!=texture||w.load!=this||!w.ready||w.frames>0||!w.sawDeferredZeroTimestampFrame)return;
                                w.sawDeferredZeroTimestampFrame=false;
                                w.minValidFrameNanos=0L;
                                w.frames=1;
                                w.pauseFrameGate.onFrame(1);
                                loads.frame(this,android.os.SystemClock.uptimeMillis());
                                w.load=null;
                                scheduleLoads();
                                w.showFrame();
                                main.post(StageActivity.this::syncRailActivity);
                            },StageReenterPolicy.ZERO_TIMESTAMP_REVEAL_FALLBACK_MS);
                        }
                    }else{
                        loads.failed(this,now);
                        if(w.load==this)w.load=null;
                    }
                    android.util.Log.i("WorkbenchLoad","OPENED id="+w.id+" ok="+result.getBoolean("success")+" reused="+result.getBoolean("reusedTask")+" frames="+w.frames);
                    if(ending)return;
                    if(w.removed){if(result.getBoolean("success"))worker.execute(()->{try{remote.closeLiveWindow(result.getInt("displayId"),session);}catch(Exception ignored){}});scheduleLoads();return;}
                    if(result.getBoolean("success")){
                        if(!rebind)w.openedIgnoreRestrictions=ignoreRestrictions;
                        int openedDisplay=result.getInt("displayId");if(w.display!=openedDisplay){
                            focusGate.invalidate();
                            railActivity.forget(w.display);railActivity.forget(openedDisplay);w.activityPaused=false;w.pauseEscapeGuard.onResumedOrReset();railActivityFailed=false;
                            w.clearRailFrame();
                            w.portraitLayout.reset();w.portraitSourceValid=false;w.portraitImeKnown=false;
                            w.portraitImeVisible=false;w.portraitProbedAt=0;
                        }
                        w.display=openedDisplay;
                        w.bufferEdge=result.getInt("bufferEdge");w.sizeRenderTarget();
                        if(w.reflowAfterOpen){w.reflowAfterOpen=false;layoutDirty=true;}
                        if(!w.available||metadataGeneration!=w.metadataGeneration){
                            w.failed=true;w.ready=false;
                            if(w.available)retryWindow(w);
                            else{
                                w.launchAuthorized=false;pendingSelection=RailLazyLoadPolicy.clearPendingSelection(pendingSelection,w.id);
                                failParallelSelection(w);syncRailActivity();
                            }
                            scheduleLoads();return;
                        }
                        if(w.windowId.equals(pendingAppLockWindowId))pendingAppLockWindowId=null;
                        if(w.activeSurface==texture){w.ready=true;w.showFrame();boolean choosing=pendingSelection==w.id;
                            ParallelSelection selected=parallelSelection;
                            if(selected!=null&&selected.window()==w)commitParallelSelection(selected);
                            if(choosing){pendingSelection=-1;select(w);}updateTitle();if(!choosing)focusCurrent();}
                    }else{
                        w.requested=false;w.failed=true;w.reflowAfterOpen=false;w.minValidFrameNanos=0L;w.postReclaimPending=false;w.postReclaimFrameAfterNanos=0L;w.sawDeferredZeroTimestampFrame=false;w.syncTextureOpacity();
                        if(!rebind&&w.display<0){canvasBudget.release(w.id);w.qualityChosen=false;w.plannedBufferEdge=0;}
                        failParallelSelection(w);
                        if(result.getBoolean("appLockPending"))pendingAppLockWindowId=w.windowId;
                        else{
                            w.launchAuthorized=false;pendingSelection=RailLazyLoadPolicy.clearPendingSelection(pendingSelection,w.id);
                            if(w.windowId.equals(pendingAppLockWindowId))pendingAppLockWindowId=null;
                        }
                        if(w.activeSurface==texture){w.ready=false;w.cover.showStatus(result.getString("userMessage","暂时无法打开 · 点按重试"));}
                    }
                    getSharedPreferences("workspace",MODE_PRIVATE).edit().putString("last_stage_report",result.getString("detail")).apply();
                    changed();scheduleLoads();
                });
            });
        }
    }
    private Bundle openConfiguredLiveWindow(IWorkbenchService remote,AppWindow w,Surface surface,
            int width,int height,int dpi,int bufferEdge,boolean ignoreRestrictions)throws RemoteException{
        try{
            Bundle configured=remote.openLiveInstanceConfigured(
                    w.windowId,w.component,w.userId,surface,width,height,dpi,getTaskId(),bufferEdge,ignoreRestrictions,session);
            if(configured!=null)return configured;
        }catch(RemoteException ignored){
            // Fall back cleanly if connected to a pre-update helper before re-activation.
        }
        return w.userId==0
                ?remote.openLiveInstanceWithBuffer(w.windowId,w.component,surface,width,height,dpi,getTaskId(),bufferEdge,session)
                :remote.openLiveInstanceForUser(w.windowId,w.component,w.userId,surface,width,height,dpi,getTaskId(),bufferEdge,session);
    }
    private boolean shouldAutoLoad(AppWindow w){
        if(w==null||w.removed||w.closing)return false;
        boolean primaryCard=slots.primaryCard(w.id);
        boolean alreadyOpened=w.requested||w.display>=0;
        boolean pendingSelected=pendingSelection==w.id||(parallelSelection!=null&&parallelSelection.window()==w);
        boolean parallel=parallelMode();
        boolean visibleTile=parallel&&parallelTile(w)>=0;
        return RailLazyLoadPolicy.shouldAutoLoad(
                primaryCard,alreadyOpened,w.launchAuthorized,pendingSelected,parallel,visibleTile,railActivity.keepActive());
    }
    private void ensureWindowLoading(AppWindow w,boolean prioritize){
        if(ending||w==null||w.removed||w.closing)return;
        if(!w.available){
            w.failed=true;w.ready=false;w.launchAuthorized=false;
            pendingSelection=RailLazyLoadPolicy.clearPendingSelection(pendingSelection,w.id);
            w.cover.showStatus(RailLazyLoadPolicy.waitingStatus(false,false));
            failParallelSelection(w);syncRailActivity();
            return;
        }
        w.launchAuthorized=true;
        if(w.ready||service==null)return;
        if(w.failed){
            retryWindow(w,prioritize);
            return;
        }
        if(w.load==null&&w.activeSurface!=null){
            w.load=new LoadRequest(w,w.activeSurface);
            loads.add(w.load);
            w.cover.showStatus(RailLazyLoadPolicy.waitingStatus(true,true));
        }
        if(w.load!=null&&prioritize)loads.prioritize(w.load);
        scheduleLoads();
    }
    private void ensureCardLoading(AppWindow target,boolean prioritize){
        if(target==null)return;
        ensureWindowLoading(target,prioritize);
        for(AppWindow member:cardMembers(target))if(member!=target)ensureWindowLoading(member,prioritize);
    }
    private void ensurePrimaryCardLoading(){
        AppWindow p=primary();
        if(p!=null)ensureCardLoading(p,true);
    }
    private void enqueueDeferredWindows(){
        if(ending||service==null)return;
        for(AppWindow w:windows){
            if(!w.ready&&!w.removed&&!w.closing&&w.load==null&&shouldAutoLoad(w)){
                ensureWindowLoading(w,slots.primaryCard(w.id));
            }
        }
    }
    private void scheduleLoads(){
        main.removeCallbacks(loadTick);
        if(ending||stopped||stageSurfaceResumePending||stageReclaimPending||stageReclaimRunning||!loads.busy())return;
        long delay=loads.nextDelayMs(android.os.SystemClock.uptimeMillis());
        if(delay<0)return;
        if(delay==0&&(paused||resizing||externalPicker||(activeDialog!=null&&activeDialog.isShowing())))return;
        main.postDelayed(loadTick,delay);
    }
    private void advanceLoads(){
        if(ending||stopped||stageSurfaceResumePending||stageReclaimPending||stageReclaimRunning)return;long now=android.os.SystemClock.uptimeMillis();LoadRequest expired=loads.expire(now);
        if(expired!=null){
            if(expired.window.load==expired)expired.window.load=null;
            if(!expired.window.removed&&expired.window.frames==0){
                expired.window.cover.showStatus("正在等待画面 · 点按查看");
                android.util.Log.w("WorkbenchLoad","FRAME_TIMEOUT "+expired.window.component);
                recoverFirstFrame(expired);
            }
        }
        if(!paused&&!resizing&&!externalPicker&&(activeDialog==null||!activeDialog.isShowing())){
            LoadRequest next=loads.next(now);if(next!=null)next.start();
        }
        scheduleLoads();
    }
    private void recoverFirstFrame(LoadRequest request) {
        AppWindow window = request.window;
        if (!request.reusedTask || window.activeSurface != request.texture || !window.ready
                || window.closing || window.display <= 0 || window.bufferEdge != 0 || paused || externalPicker
                || (activeDialog != null && activeDialog.isShowing())
                || !LiveCanvasPolicy.needsTaskRevealTransition(
                        Build.MANUFACTURER, Build.DEVICE, Build.VERSION.SDK_INT)) return;
        IWorkbenchService remote = service;
        int display = window.display;
        worker.execute(() -> {
            try {
                if (remote.recoverLiveWindowFrame(display, session)) main.post(this::focusCurrent);
            } catch (RemoteException | RuntimeException failure) {
                android.util.Log.w("WorkbenchLoad", "Unable to recover the first frame", failure);
            }
        });
    }

    private boolean handleTouch(AppWindow w,MotionEvent event){
        int action=event.getActionMasked();
        boolean down=action==MotionEvent.ACTION_DOWN;
        if(down){portraitHint.hide();w.portraitInputGeneration++;w.portraitSourceValid=false;}
        if(down&&!parallelMode())dockVisibility.interact();
        if(ending||w.closing||w.removed){if(w.touching)w.cancelTouch();return false;}
        boolean parallel=parallelMode();
        // Side-card gestures belong to the workspace, even when the app surface needs recovery.
        if(!parallel&&!slots.primaryCard(w.id)){if(w.touching)w.cancelTouch();return !railHidden()&&handleRailTouch(w,event);}
        if(stageSurfaceBlocksInput(w)){
            if(w.touching)w.cancelTouch();
            if(down)retryStageWindow(w);
            return true;
        }
        if(parallel&&(parallelTile(w)<0||parallelResizeAxis!=null)){if(w.touching)w.cancelTouch();return false;}
        // Keep the rest of the stage interactive while another window changes its canvas.
        if(w.inputResize!=null||w.fullscreenPreview!=null){if(w.touching)w.cancelTouch();return true;}
        if(railNeedsResume(w)){
            if(w.touching)w.cancelTouch();
            if(down){
                if(parallel){railActivityFailed=false;syncRailActivity();}
                else resumeRailCard(w,this::focusCurrent,null);
            }
            return true;
        }
        if(down){
            boolean switched=false;
            if(parallel){
                parallelSelection=null;
                if(!w.ready){if(w.touching)w.cancelTouch();select(w);return true;}
                pendingSelection=-1;
                if(parallelFocus!=w){
                    switched=true;
                    focusParallelWindow(w);
                    applyParallelFrame();
                    main.post(this::saveState);
                }
            }else if(slots.primary()!=w.id){
                switched=true;
                keyboard.release(service,session);slots.select(w.id);
                draft.options(draft.snapshot().options.remember(w.component));
                arrange(false);saveState();updateTitle();refreshDock();
            }
            // Touches delivered via the non-focusable HostTouchLayer do not steal focus to display 0,
            // avoiding the per-touch focusTopTask + syncInputTransactions stall. When touches arrive
            // directly on the focusable host window (or switch target / after focus invalidation),
            // restore target focus ahead of ACTION_DOWN on the FIFO input queue.
            boolean proxied=touchLayer!=null&&touchLayer.isDispatching();
            if(!proxied||switched||focusGate.shouldRequestFocusOnTouch(w.display)){
                focusCurrent();
            }
        }
        if(!w.ready){if(w.touching)w.cancelTouch();return true;}
        if(down){
            requestUnbufferedTouch(w,event);
            w.cancelTouch();w.touching=true;touchForwardedDown=true;
        }
        if(!w.touching)return true;
        forwardVerified(w,event);
        if(down&&!inputGuideShown&&!inputStatusVerified){
            main.removeCallbacks(checkInputStatusTask);
            main.postDelayed(checkInputStatusTask,120);
        }
        if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){
            w.finishTouch();
            adaptFullscreenPrimary();
            if(action==MotionEvent.ACTION_UP){
                long now=SystemClock.uptimeMillis();
                lastTouchUpAt=now;
                activityProbe.markActive(now);
                scheduleImeProbe(w,220);
            }
        }else{
            long now=event.getEventTime();
            if(action!=MotionEvent.ACTION_MOVE||w.lastTouch==null||now-w.lastTouchSnapshotAt>=32L){
                if(w.lastTouch!=null)w.lastTouch.recycle();
                w.lastTouch=MotionEvent.obtainNoHistory(event);
                w.lastTouchSnapshotAt=now;
            }
        }
        return true;
    }
    private void requestUnbufferedTouch(AppWindow w,MotionEvent event){
        if(touchLayer!=null&&touchLayer.isDispatching())touchLayer.requestUnbufferedDispatch(event);
        else w.requestUnbufferedDispatch(event);
    }
    private static MotionEvent obtainCancelEvent(MotionEvent snapshot){
        if(snapshot==null)return null;
        int action=snapshot.getActionMasked();
        if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL)return null;
        if(action!=MotionEvent.ACTION_POINTER_UP){
            MotionEvent cancel=MotionEvent.obtain(snapshot);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            return cancel;
        }
        int[] indices=LiveTouchTracker.cancelIndicesForSnapshot(
                action,snapshot.getPointerCount(),snapshot.getActionIndex());
        if(indices.length==0)return null;
        MotionEvent.PointerProperties[] props=new MotionEvent.PointerProperties[indices.length];
        MotionEvent.PointerCoords[] coords=new MotionEvent.PointerCoords[indices.length];
        for(int i=0;i<indices.length;i++){
            MotionEvent.PointerProperties p=new MotionEvent.PointerProperties();
            MotionEvent.PointerCoords c=new MotionEvent.PointerCoords();
            snapshot.getPointerProperties(indices[i],p);
            snapshot.getPointerCoords(indices[i],c);
            props[i]=p;
            coords[i]=c;
        }
        return MotionEvent.obtain(snapshot.getDownTime(),snapshot.getEventTime(),MotionEvent.ACTION_CANCEL,
                indices.length,props,coords,snapshot.getMetaState(),snapshot.getButtonState(),
                snapshot.getXPrecision(),snapshot.getYPrecision(),snapshot.getDeviceId(),
                snapshot.getEdgeFlags(),snapshot.getSource(),snapshot.getFlags());
    }
    private void forwardVerified(AppWindow w,MotionEvent event){try{if(service!=null&&w.display>=0)service.liveTouch(w.display,event,session);}catch(Exception e){focusGate.invalidate();notice("输入连接中断");}}
    private boolean railActivityFailed;
    private RailActivityPolicy.Card railCard(AppWindow w){
        WorkspaceCard card=w==null?null:slots.card(w.id);if(card==null)return null;
        List<AppWindow> members=cardMembers(w);int[] displays=new int[members.size()];int count=0;boolean ready=true,pauseReady=true;
        for(AppWindow member:members){
            ready&=member.ready&&!member.removed&&!member.closing&&member.display>0;
            pauseReady&=member.requestedCanvas==null&&member.pauseFrameGate.pauseReady(member.frames);
            if(member.display>0)displays[count++]=member.display;
        }
        boolean cardReady=ready&&count==members.size();
        return new RailActivityPolicy.Card(card.id,slots.primaryCard(w.id),cardReady,cardReady&&pauseReady,java.util.Arrays.copyOf(displays,count));
    }
    private boolean railNeedsResume(AppWindow w){
        if(!railActivity.hasInactive())return false;
        WorkspaceCard card=w==null?null:slots.card(w.id);if(card==null)return false;
        if(card.apps.size()<=1)return railActivity.inactive(w.display);
        for(AppWindow member:windows)if(slots.card(member.id)==card&&railActivity.inactive(member.display))return true;
        return false;
    }
    private List<RailActivityPolicy.Card> railCards(){
        List<RailActivityPolicy.Card> result=new ArrayList<>();
        for(int i=0;i<slots.size();i++)for(AppWindow w:windows)if(slots.slotOf(w.id)==i&&slots.representative(w.id)==w.id){RailActivityPolicy.Card card=railCard(w);if(card!=null)result.add(card);}
        return result;
    }
    private boolean railActivitySettled(){
        return started&&!ending&&!paused&&!stopped&&!externalPicker&&!restoring&&!animating&&lastFrameNanos==0&&!resizing&&!canvasSettling()
                &&!layoutDirty&&!railDragArmed&&!trackingRail&&!dockDragging&&pendingSelection==-1
                &&(splitPreview==null||splitCommitting&&!splitDivider.dragging())
                &&(activeDialog==null||!activeDialog.isShowing());
    }
    private void syncRailActivity(){
        if(railActivityFailed||railActivityCalls!=0||ending||stageSurfaceResumePending||stageReclaimPending||stageReclaimRunning||service==null||draft==null)return;
        if(parallelMode()&&(!started||paused||stopped||externalPicker))return;
        for(AppWindow w:windows)if(w.railPreviewHeldForResize&&!railActivity.inactive(w.display)
                &&(railActivity.effectiveKeepActive()||slots.primaryCard(w.id)))w.awaitRailFrame(w.railPreviewAfter);
        RailActivityPolicy.Request request=railActivity.sync(railCards(),railActivitySettled());
        if(request!=null)enqueueRailActivity(request,request.active()?this::focusCurrent:null,null);
    }
    private void onParallelModeChanged(){
        parallelSelection=null;
        parallelDropTarget=null;parallelDropSourceId=null;parallelInsertPreviewSlot=-1;
        parallelFocus=null;
        parallelTiles.clear();
        if(parallelMode()){
            syncParallelTiles();
            notice("轻点悬浮球打开 Dock，可拖动贴边");
        }
        keyboard.release(service,session);
        cancelPresentationTouches();
        railActivityFailed=false;
        railActivity.setInteractive(parallelMode());
        enqueueDeferredWindows();
        focusCurrent();
        syncRailActivity();
    }
    private void updateRailPausedVisuals(){
        long nowMs=android.os.SystemClock.uptimeMillis();
        for(AppWindow w:windows){
            boolean pausedNow=railActivity.isPaused(w.display);
            w.activityPaused=pausedNow;
            if(pausedNow)w.pauseEscapeGuard.onPaused(nowMs);
            else w.pauseEscapeGuard.onResumedOrReset();
        }
        applyFrame();
    }
    private void reapplyPausedRailWindow(AppWindow w){
        IWorkbenchService remote=service;
        if(remote==null||w==null||w.removed||w.closing||w.display<=0||ending||paused||stopped
                ||railActivityCalls!=0||railActivity.effectiveKeepActive()
                ||slots.primaryCard(w.id)||!railActivity.isPaused(w.display))return;
        int display=w.display;
        worker.execute(()->{
            try{remote.setLiveWindowsActive(new int[]{display},false,session);}
            catch(Exception ignored){}
        });
    }
    private void enqueueRailActivity(RailActivityPolicy.Request request,Runnable resumed,Runnable cancelled){
        IWorkbenchService remote=service;
        if(remote==null){boolean current=railActivity.complete(request,false);if(current){railActivityFailed=true;notice("恢复侧栏失败，请重试");if(cancelled!=null)cancelled.run();}return;}
        int[] displays=request.displays();
        List<AppWindow> members=new ArrayList<>();
        for(int display:displays)for(AppWindow w:windows)if(w.display==display){members.add(w);break;}
        if(!request.active()&&!iconRail()&&!railHidden())retainRailFrames(members);
        railActivityCalls++;worker.execute(()->{
            long requestedAt=System.nanoTime();
            Bundle result;try{result=remote.setLiveWindowsActive(displays,request.active(),session);if(result==null)result=new Bundle();}
            catch(Exception error){result=new Bundle();result.putString("detail",error.toString());}
            Bundle response=result;main.post(()->{
                boolean success=response.getBoolean("success");RailActivityPolicy.Completion completion=railActivity.finish(request,success);
                boolean current=completion.current();railActivityCalls--;
                if(ending)return;
                // A successful resume or a rolled-back pause can start producing real frames again.
                boolean mayBeLive=request.active()?success:!success;
                if(mayBeLive)for(AppWindow w:members)if(!w.removed)w.awaitRailFrame(requestedAt);
                if(completion.refreshVisuals())updateRailPausedVisuals();
                if(current&&success){if(resumed!=null)resumed.run();}
                else if(current){railActivityFailed=true;notice(request.active()?"恢复侧栏失败，请重试":"暂停侧栏失败，已保留当前画面");if(cancelled!=null)cancelled.run();}
                else if(cancelled!=null)cancelled.run();
                if(railActivityCalls==0)syncRailActivity();
            });
        });
    }
    private void retainRailFrames(List<AppWindow> members){
        for(AppWindow w:members){
            if(w.activityPaused)continue;
            w.retainRailFrame();
        }
    }
    private void resumeRailCard(AppWindow w,Runnable resumed,Runnable cancelled){
        railActivityFailed=false;RailActivityPolicy.Request request=railActivity.resume(railCard(w));
        if(request==null)resumed.run();else enqueueRailActivity(request,resumed,cancelled);
    }
    private void select(AppWindow w){select(w,null);}
    private void select(AppWindow w,Runnable after){
        if(ending||w.removed||w.closing)return;
        if(stageSurfaceBlocksInput(w)){
            if(stageSurfaceResumePending||stageReclaimPending||stageReclaimRunning){deferredStageSelection=w;deferredStageSelectionAfter=after;}
            else retryStageWindow(w);
            return;
        }
        if(parallelMode()){requestParallelSelection(w,focusedParallelCardId());return;}
        resumeRailCard(w,()->{if(!parallelMode())selectNow(w,after);},null);
    }
    private void selectNow(AppWindow w,Runnable after){
        if(ending||w.removed||w.closing)return;
        keyboard.release(service,session);
        if(draft!=null)draft.options(draft.snapshot().options.remember(w.component));
        if(!w.ready){saveState();arrange(true);refreshDock();pendingSelection=w.id;boolean wasFailed=w.failed;ensureCardLoading(w,true);if(!wasFailed&&w.available){notice("正在打开 "+w.name);syncRailActivity();}return;}pendingSelection=-1;
        for(AppWindow other:windows)other.cancelTouch();
        // StageSlots.select() returns false when w is already primary. Focus history must still
        // record it, otherwise the first app is never in history and dismissing the current one
        // cannot find a previous app to return to.
        focusHistory.record(w.id);
        boolean wasPrimary=slots.primaryCard(w.id),selected=slots.select(w.id);
        if(selected){
            boolean stale=cardHasStaleCanvas(w.id);
            boolean orientationChanged=!wasPrimary&&stale&&cardHasOrientationMismatch(w.id);
            presentation.deferPrimaryCanvas(wasPrimary,stale&&!orientationChanged);arrange(true);
            if(!wasPrimary)finishSplitPreview();
            if(orientationChanged){
                resizeCanvas(CanvasSize.nativeDisplay(logicalWidth,logicalHeight,density),true,presentation.workspaceFullscreen(),true);
            }
            android.util.Log.i("WorkbenchScene","SELECT id="+w.id+" display="+w.display+" at="+SystemClock.uptimeMillis());
        }
        focusCurrent();updateTitle();refreshDock();saveState();if(appPanel!=null)appPanel.refresh();
        activityProbe.markActive(SystemClock.uptimeMillis());
        if(after!=null)after.run();syncRailActivity();
    }
    private String focusedParallelCardId(){
        WorkspaceCard card=slots.card(parallelFocus==null?slots.primary():parallelFocus.id);
        return parallelTiles.replacementTarget(card==null?null:card.id);
    }
    private int focusedParallelTile(){return parallelTiles.indexOf(focusedParallelCardId());}
    private void requestParallelSelection(AppWindow w,String targetCardId){
        requestParallelSelection(w,targetCardId,false);
    }
    private void requestParallelSelection(AppWindow w,String targetCardId,boolean drop){
        requestParallelSelection(w,targetCardId,drop,false);
    }
    private void requestParallelSelection(AppWindow w,String targetCardId,boolean drop,boolean addedForDrop){
        if(ending||w.removed||w.closing)return;
        ParallelSelection selected=new ParallelSelection(w,targetCardId,drop,addedForDrop);
        parallelSelection=selected;
        resumeRailCard(w,()->{
            if(parallelSelection!=selected)return;
            if(w.ready){commitParallelSelection(selected);return;}
            if(!drop&&parallelTile(w)>=0){focusParallelWindow(w);applyParallelFrame();focusCurrent();}
            boolean wasFailed=w.failed;
            ensureCardLoading(w,true);
            if(!wasFailed&&w.available)notice("正在打开 "+w.name);
        },()->{if(parallelSelection==selected)parallelSelection=null;});
    }
    private void failParallelSelection(AppWindow w){
        if(parallelSelection==null||parallelSelection.window()!=w)return;
        parallelSelection=null;parallelInsertPreviewSlot=-1;applyParallelResizePreview();
        notice("暂时无法打开 "+w.name);
    }
    private void commitParallelSelection(ParallelSelection selected){
        if(parallelSelection!=selected||!parallelMode())return;
        parallelSelection=null;
        AppWindow w=selected.window();
        if(w.removed||w.closing||!w.ready)return;
        syncParallelTiles();
        WorkspaceCard card=slots.card(w.id);
        if(card==null)return;
        if(selected.addedForDrop()&&!ParallelSession.ADD_NEW.equals(selected.targetCardId()))parallelTiles.conceal(card.id);
        boolean revealed;
        if(selected.drop()){
            revealed=parallelTiles.drop(card.id,selected.targetCardId());
            parallelInsertPreviewSlot=-1;
            if(!revealed){applyParallelResizePreview();return;}
        }else revealed=parallelTiles.reveal(card.id,selected.targetCardId());
        if(parallelTile(w)<0)return;
        focusParallelWindow(w);
        if(revealed)setParallelControlsVisible(false);
        if(revealed||layoutDirty){liveReflow=true;layoutDirty=true;relayout(true);}
        else applyParallelFrame();
        focusCurrent();refreshDock();saveState();
        if(appPanel!=null)appPanel.refresh();
        syncRailActivity();
    }
    private void focusParallelWindow(AppWindow w){
        if(parallelFocus==w)return;
        AppWindow previous=parallelFocus==null?inputTarget():parallelFocus;
        keyboard.release(service,session);
        if(previous!=null&&previous!=w)previous.cancelTouch();
        parallelFocus=w;
        refreshDock();
    }
    private void notice(String message){if(!ending)Toast.makeText(this,message,Toast.LENGTH_SHORT).show();}
    private void updateTitle(){for(AppWindow w:windows)if(w.id==slots.primary()){String name=cardName(w);toolbar.appName(name);if(topRailHandle!=null)topRailHandle.appName(name);}}
    private boolean parallelMode(){return presentation.parallelMode();}
    private boolean iconRail(){return style.cardMode==WorkspaceStyle.CARDS_ICONS;}
    private boolean railHidden(){return style.railHidden;}
    private boolean topRail(){return layout().topRail();}
    private boolean topHandleMenu(){return !parallelMode()&&(topRail()||railHidden());}
    private float sideTilt(){return iconRail()||topRail()?0:style.railRight?-StageLayout.SIDE_YAW:StageLayout.SIDE_YAW;}
    private void syncParallelTiles(){parallelTiles.sync(slots.activeCardIds());}
    private int parallelTile(AppWindow w){
        WorkspaceCard card=slots.card(w.id);int actual=card==null?-1:parallelTiles.indexOf(card.id);
        int count=Math.min(ParallelSession.MAX_VISIBLE,parallelTiles.size()+(parallelInsertPreviewSlot>=0?1:0));
        return ParallelSession.displayedSlot(actual,parallelInsertPreviewSlot,count);
    }
    private StageLayout layout(){
        float uiDensity=getResources().getDisplayMetrics().density;
        boolean dockVisible=draft==null||draft.snapshot().options.dockVisible;
        boolean dockAutoHide=draft!=null&&draft.snapshot().options.dockAutoHide;
        if(geometry==null||!geometry.matches(scene.getWidth(),scene.getHeight(),uiDensity,presentation.workspaceFullscreen(),slots.size(),style)
                ||geometryDockVisible!=dockVisible||geometryDockAutoHide!=dockAutoHide){
            geometry=new StageLayout(scene.getWidth(),scene.getHeight(),uiDensity,presentation.workspaceFullscreen(),slots.size(),style);
            StageLayout normalCanvas=canvasLayout();
            StageLayout.Bounds normalPrimary=normalCanvas.canvasTarget(0,0);
            geometry.railAspectRatio=normalPrimary.width()/normalPrimary.height();
            geometry.railReferenceHeight=normalCanvas.railHeight();
            geometryDockVisible=dockVisible;
            geometryDockAutoHide=dockAutoHide;
        }
        // Fork change: when the dock auto-hides on a phone, the persistent "显示 Dock" pill used to
        // overlap the primary app's bottom bar. Keep a fixed reveal strip so the pill sits in dead
        // space. Math.max preserves the taller full-dock reserve while the dock is actually shown.
        // Canvas logical size comes from window metrics, so this display-only reserve cannot
        // reconfigure the app or trigger RESIZE_EMPTY_RESTORE.
        float revealStrip=geometry.reservesRevealPillStrip(dockVisible,dockAutoHide)
                ?dp(StageLayout.DOCK_REVEAL_RESERVE_DP):0;
        float shownDock=dockShown&&presentation.showsDock()?dp(geometry.dockInsetDp()):0;
        geometry.dockInset=Math.max(revealStrip,shownDock);
        return geometry;
    }
    private StageLayout canvasLayout(){return canvasLayout(false);}
    private StageLayout canvasLayout(boolean fullscreen){
        // Workspace fullscreen fills the scene edge to edge, so the primary canvas follows the
        // same scene geometry and keeps the pane proportional. Every other presentation change
        // keeps the ordinary safe-area canvas untouched.
        float uiDensity=getResources().getDisplayMetrics().density;
        int width,height;
        if(fullscreen){width=Math.max(1,scene.getWidth());height=Math.max(1,scene.getHeight());}
        else{
            android.view.WindowMetrics metrics=getWindowManager().getCurrentWindowMetrics();
            android.graphics.Rect bounds=metrics.getBounds();
            android.graphics.Insets safe=InsetBackdropHost.safeInsets(metrics.getWindowInsets(),bounds.width(),bounds.height(),uiDensity);
            width=Math.max(1,bounds.width()-safe.left-safe.right);height=Math.max(1,bounds.height()-safe.top-safe.bottom);
        }
        if(canvasGeometry==null||!canvasGeometry.matches(width,height,uiDensity,fullscreen,slots.size(),style))
            canvasGeometry=new StageLayout(width,height,uiDensity,fullscreen,slots.size(),style);
        canvasGeometry.dockInset=reservesDockCanvas(canvasGeometry)?dp(canvasGeometry.dockInsetDp()):0;
        return canvasGeometry;
    }
    private boolean reservesDockCanvas(StageLayout targetLayout){
        if(draft==null)return targetLayout.reservesDockCanvas(true,false);
        WorkspaceOptions options=draft.snapshot().options;
        return targetLayout.reservesDockCanvas(options.dockVisible,options.dockAutoHide);
    }
    private float railLeft(){return layout().railLeft();}
    private float railRight(){return layout().railRight();}
    private float railTop(){return layout().railTop();}
    private int sceneGap(){return layout().gap();}
    private float railBottom(){return layout().railBottom();}
    private float railWidth(){return layout().railWidth();}
    private int railEntries(){return layout().railEntries();}
    private void clampRail(){railOffset=layout().clampOffset(railOffset);}
    private StageLayout.Bounds target(int slot){return layout().target(slot,railOffset);}
    private boolean canResizeParallel(){
        return parallelMode()&&scene.getWidth()>0&&!ending&&!paused&&!stopped&&!externalPicker
                &&parallelResizeAxis==null&&!animating&&!trackingRail&&!dockDragging
                &&(activeDialog==null||!activeDialog.isShowing())&&(splitDivider==null||!splitDivider.dragging());
    }
    private boolean beginParallelResize(Axis axis){
        if(!canResizeParallel())return false;
        for(AppWindow w:windows)w.cancelTouch();
        parallelResizeAxis=axis;
        parallelResizePending=parallelResizePreview=presentation.parallelFraction(axis);
        return true;
    }
    private float displayedFraction(Axis axis){
        return parallelResizeAxis==axis?parallelResizePreview:presentation.parallelFraction(axis);
    }
    private float[] displayedFractions(boolean preview){
        Axis[] axes=Axis.values();
        float[] values=new float[axes.length];
        for(Axis axis:axes)values[axis.ordinal()]=preview?displayedFraction(axis):presentation.parallelFraction(axis);
        return values;
    }
    private ParallelLayout parallelLayout(boolean preview){
        int count=Math.min(ParallelSession.MAX_VISIBLE,parallelTiles.size()+(parallelInsertPreviewSlot>=0?1:0));
        return new ParallelLayout(scene.getWidth(),scene.getHeight(),getResources().getDisplayMetrics().density,count,
                displayedFractions(preview),presentation.parallelPairAxis(),presentation.parallelPreset(count));
    }
    private void previewParallelResize(Axis axis,float coordinate){
        ParallelLayout committed=parallelLayout(false);
        float next=committed.constrainedFraction(axis,committed.fractionFor(axis,coordinate));
        if(next==parallelResizePending)return;
        parallelResizePending=next;
        if(parallelResizeFramePending)return;
        parallelResizeFramePending=true;
        Choreographer.getInstance().postFrameCallback(parallelResizeFrame);
    }
    private void applyParallelResizePreview(){
        ParallelLayout geometry=parallelLayout(true);
        for(AppWindow w:windows){
            if(w==parallelDragWindow||parallelTile(w)<0)continue;
            StageLayout.Bounds pane=windowTarget(w,geometry);
            if(w.x.value==pane.left&&w.y.value==pane.top&&w.width.value==pane.width()
                    &&w.height.value==pane.height())continue;
            w.x.snap(pane.left);w.y.snap(pane.top);w.width.snap(pane.width());w.height.snap(pane.height());
            applyParallelWindowPose(w);
        }
        updateParallelDividers(geometry);
    }
    private void stopParallelResizeFrame(){
        if(!parallelResizeFramePending)return;
        Choreographer.getInstance().removeFrameCallback(parallelResizeFrame);
        parallelResizeFramePending=false;
    }
    private void finishParallelResize(boolean commit){
        stopParallelResizeFrame();
        Axis axis=parallelResizeAxis;
        if(axis==null)return;
        float saved=presentation.parallelFraction(axis);
        if(commit){
            parallelResizeAxis=null;
            if(!applyParallelFraction(axis,parallelResizePending,false)&&parallelResizePreview!=saved)
                applyParallelResizePreview();
        }else if(parallelResizePreview==saved){
            parallelResizeAxis=null;
        }else{
            parallelResizeReturn=ValueAnimator.ofFloat(parallelResizePreview,saved);
            parallelResizeReturn.setDuration(160);
            parallelResizeReturn.setInterpolator(new android.view.animation.DecelerateInterpolator());
            parallelResizeReturn.addUpdateListener(animation->{
                parallelResizePreview=(float)animation.getAnimatedValue();
                applyParallelResizePreview();
            });
            parallelResizeReturn.addListener(new AnimatorListenerAdapter(){
                @Override public void onAnimationEnd(Animator animation){
                    parallelResizeReturn=null;parallelResizeAxis=null;
                }
            });
            parallelResizeReturn.start();
        }
    }
    private void cancelParallelResize(){
        parallelDividers.cancel();
        if(parallelResizeReturn==null)return;
        parallelResizeReturn.cancel();
        applyParallelResizePreview();
    }
    private boolean applyParallelFraction(Axis axis,float fraction,boolean animate){
        if(!presentation.setParallelFraction(axis,fraction))return false;
        liveReflow=true;
        layoutDirty=true;
        relayout(animate);
        return true;
    }
    private void arrange(boolean animate){
        if(scene==null||scene.getWidth()==0)return;
        boolean parallel=parallelMode();
        if(parallel){
            syncParallelTiles();
            if(parallelResizeAxis!=null)animate=false;
        }
        clampRail();if(!animate)stopAnimation();
        ParallelLayout tiles=parallel?parallelLayout(true):null;
        boolean moving=false;
        for(AppWindow w:windows){StageLayout.Bounds to=windowTarget(w,tiles);WorkspaceCard card=slots.card(w.id);
            if(w.width.value==0){w.x.snap(to.left);w.y.snap(to.top+dp(12));w.width.snap(to.width()*.96f);w.height.snap(to.height()*.96f);}
            boolean flatGroup=card.effectiveFreeform();
            float tilt=parallelMode()||slots.primaryCard(w.id)||flatGroup?0:sideTilt();
            if(animate&&!(parallelMode()&&w.parallelHidden)){w.x.target(to.left);w.y.target(to.top);w.width.target(to.width());w.height.target(to.height());w.tilt.target(tilt);}
            else{w.x.snap(to.left);w.y.snap(to.top);w.width.snap(to.width());w.height.snap(to.height());w.tilt.snap(tilt);}
            if(animate)moving|=w.x.moving()||w.y.moving()||w.width.moving()||w.height.moving()
                    ||w.tilt.moving()||w.sweep.moving()||w.sweepY.moving();
            w.setTranslationZ(slots.primaryCard(w.id)?dp(12):dp(4));w.badge.setTranslationZ(dp(20));
            if(!parallelMode())w.badge.describe(cardName(w),card.apps.size());
        }
        updateTitle();
        syncAppRequestedOrientation();
        if(!animate||(!moving&&!animating&&!fullscreenMotion.active())){
            if(!resizing&&!canvasSettling())liveReflow=false;
            finishFullscreenContent();
            applyFrame();adaptFullscreenPrimary();return;
        }
        startAnimation();
    }
    private void startAnimation(){
        if(animating||ending)return;
        portraitHint.hide();
        if(lastFrameNanos==0)animationFrames=0;
        animating=true;syncHostRefreshRate(false);Choreographer.getInstance().postFrameCallback(animation);
    }
    private void animateFrame(long time){
        if(!animating||ending)return;animating=false;
        // A commit that stalls the first frame must not advance the spring by the whole stall:
        // the first frame after startAnimation only presents the current pose.
        double dt=lastFrameNanos==0?0:(time-lastFrameNanos)/1e9;lastFrameNanos=time;boolean moving=false;animationFrames++;
        List<AppWindow> finished=null;
        for(AppWindow w:windows){
            boolean windowMoving=w.x.step(dt);windowMoving|=w.y.step(dt);windowMoving|=w.width.step(dt);windowMoving|=w.height.step(dt);windowMoving|=w.tilt.step(dt);
            boolean swiping=w.sweep.step(dt)|w.sweepY.step(dt);windowMoving|=swiping;moving|=windowMoving;
            if(w.railDragging&&!windowMoving)w.railDragging=false;
            if(w.closing&&(!swiping||closingCardExited(w))){if(finished==null)finished=new ArrayList<>();finished.add(w);}
        }
        moving|=stepFullscreenChrome(dt);
        if(!moving)finishFullscreenContent();
        frameMoving=moving;
        try{applyFrame();}finally{frameMoving=false;}
        if(finished!=null)for(AppWindow w:finished)remove(w);
        if(moving)startAnimation();else if(!animating){lastFrameNanos=0;if(!resizing&&!canvasSettling())liveReflow=false;adaptFullscreenPrimary();if(parallelMode())applyParallelFrame();else updateSplitDivider();saveState();syncRailActivity();syncHostRefreshRate(false);}
    }
    private void stopAnimation(){animating=false;lastFrameNanos=0;finishFullscreenChrome();Choreographer.getInstance().removeFrameCallback(animation);syncHostRefreshRate(false);}
    private void applyFrame(){
        backdropHost.scene.invalidateFolderBackdrop();
        if(splitPreview!=null||trackingRail||movingWindow!=null||parallelMode())portraitHint.hide();
        if(parallelMode()){applyParallelFrame();return;}
        boolean railHiddenMode=railHidden();
        for(AppWindow w:windows){
            w.parallelHidden=false;
            WorkspaceCard card=slots.card(w.id);boolean side=!slots.primaryCard(w.id),iconCard=side&&iconRail();
            boolean railHiddenSide=side&&railHiddenMode;
            boolean sharedSplit=side&&!railHiddenMode&&card.apps.size()>1&&!card.effectiveFreeform()&&!iconCard;
            StageLayout.Bounds groupBounds=side&&!railHiddenMode&&!iconCard&&card.apps.size()>1?currentCardBounds(card):null;
            boolean visible=!railHiddenSide;
            // INVISIBLE/GONE detaches a TextureView's SurfaceTexture. Icon-only and hidden rail
            // cards keep their live target attached and transparent while remaining non-interactive.
            float baseZ=slots.primaryCard(w.id)?dp(12)+dp(24)*card.placements.get(w.windowId).order/Math.max(1,card.apps.size()):dp(4);
            if(slots.primary()==w.id)baseZ=dp(40);
            if(w.railDragging)baseZ=dp(44);
            else if(side&&(w.closing||(trackingRail&&touchedSide!=null&&slots.card(touchedSide.id)==card&&(Math.abs(w.sweep.value)>.5||Math.abs(w.sweepY.value)>.5))))baseZ=dp(22);
            w.setTranslationZ(baseZ);
            boolean chromeVisible=slots.primaryCard(w.id)&&card.effectiveFreeform();
            w.chrome.setVisibility(chromeVisible?View.VISIBLE:View.GONE);
            if(chromeVisible)w.chrome.position((float)(w.x.value+w.sweep.value),(float)(w.y.value+w.sweepY.value),(float)w.width.value,(float)w.height.value,baseZ+dp(1));
            w.setImportantForAccessibility(!railHiddenSide&&!iconCard&&!(side&&w.activityPaused)?View.IMPORTANT_FOR_ACCESSIBILITY_AUTO:View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            float width=(float)w.width.value,height=(float)w.height.value;
            if(width<=0||height<=0)continue;
            float x=(float)(w.x.value+w.sweep.value),y=(float)(w.y.value+w.sweepY.value);
            if(card.id.equals(fullscreenContentCard)&&!previewing(w)){
                // The pane follows the layout spring. Its live image still has the aspect ratio
                // of the last committed buffer until the new one is presented.
                StageLayout.Bounds content=StageLayout.fitCanvas(new StageLayout.Bounds(x,y,x+width,y+height),w.canvasWidth,w.canvasHeight);
                x=content.left;y=content.top;width=content.width();height=content.height();
            }
            if(previewing(w))w.pose.applyBounds(w,x,y,width,height,w.canvasWidth,w.canvasHeight);
            else if(sharedSplit)w.pose.applyWindow(w,x,y,width,height,w.canvasWidth,w.canvasHeight,(float)w.tilt.value,presentedPerspectiveHorizon(),groupBounds.width(),style.railRight?groupBounds.right:groupBounds.left);
            else w.pose.applyWindow(w,x,y,width,height,w.canvasWidth,w.canvasHeight,(float)w.tilt.value,presentedPerspectiveHorizon());
            boolean singleFlatCard=!w.portraitCanvas&&!card.effectiveFreeform()&&card.apps.size()==1;
            boolean allowCoverCrop=!previewing(w)&&!iconCard&&!railHiddenSide
                    &&((side&&(w.canvasStale||singleFlatCard))||(!side&&(w.canvasStale||singleFlatCard)&&!presentation.workspaceFullscreen()));
            w.syncContentCrop(allowCoverCrop,width,height);
            w.syncOutline();
            boolean topRailMode=topRail();
            boolean settledSide=side&&!railHiddenMode&&!w.railDragging&&Math.abs(w.width.value-windowTarget(w).width())<1;
            if(settledSide){
                if(topRailMode){
                    float scaleX=width/w.canvasWidth;
                    int clipLeft=Math.max(0,Math.min(w.canvasWidth,(int)Math.ceil((railLeft()-x)/scaleX)));
                    int clipRight=Math.max(clipLeft,Math.min(w.canvasWidth,(int)Math.floor((railRight()-x)/scaleX)));
                    w.syncClipBounds(true,clipLeft,0,clipRight,w.canvasHeight);
                }else{
                    float scaleY=height/w.canvasHeight;
                    int top=Math.max(0,Math.min(w.canvasHeight,(int)Math.ceil((presentedRailTop()-y)/scaleY)));
                    int bottom=Math.max(top,Math.min(w.canvasHeight,(int)Math.floor((presentedRailBottom()-y)/scaleY)));
                    w.syncClipBounds(true,0,top,w.canvasWidth,bottom);
                }
            }
            else w.syncClipBounds(false,0,0,0,0);
            float dismissOffset=topRailMode?Math.max(0f,-(float)w.sweepY.value):(float)Math.abs(w.sweep.value);
            float dismissExtent=topRailMode?Math.max(dp(40),(float)w.height.value*.85f+dp(12)):Math.max(dp(40),(float)w.width.value*.85f+dp(12));
            float alpha=w.railDragging?1:1-Math.min(.96f,dismissOffset/dismissExtent);
            w.setAlpha(StagePresentation.previewAlpha(alpha,visible,iconCard,side&&w.activityPaused));
            w.badge.setPausedDescription(StagePresentation.describesRailPause(visible,side,iconCard,w.activityPaused));
            w.badge.setDeferredDescription(RailLazyLoadPolicy.describesDeferred(
                    visible,side,w.ready||w.requested||w.display>=0||w.load!=null||w.failed,w.available));
            boolean representative=slots.representative(w.id)==w.id;
            if(!representative||!side||railHiddenMode){
                if(w.badge.getVisibility()!=View.INVISIBLE)w.badge.setVisibility(View.INVISIBLE);
                continue;
            }
            w.badge.setAlpha(iconCard||topRailMode?alpha:alpha*Math.min(1,Math.abs((float)w.tilt.value)/StageLayout.SIDE_YAW));
            boolean split=card.apps.size()>1;
            int badgeSize=iconCard?Math.round(layout().railBadgeSize())
                    :StageLayout.railPreviewBadgeSize(layout().railBadgeSize(),getResources().getDisplayMetrics().density,topRailMode);
            FrameLayout.LayoutParams badgeLayout=(FrameLayout.LayoutParams)w.badge.getLayoutParams();
            if(badgeLayout.width!=badgeSize||badgeLayout.height!=badgeSize){badgeLayout.width=badgeSize;badgeLayout.height=badgeSize;w.badge.setLayoutParams(badgeLayout);}
            float badgeX,badgeY;
            if(iconCard&&split){
                StageLayout.Bounds badgeBounds=target(slots.slotOf(w.id));
                badgeX=badgeBounds.left+(badgeBounds.width()-badgeSize)/2;
                badgeY=badgeBounds.top+(badgeBounds.height()-badgeSize)/2;
            }
            else if(topRailMode&&!iconCard){
                float cardLeft=split?groupBounds.left:x;
                float cardTop=split?groupBounds.top:y;
                badgeX=cardLeft+dp(4);
                badgeY=cardTop+dp(4);
            }
            else{
                if(split){
                    float scale=width/w.canvasWidth,scaleY=height/w.canvasHeight;
                    w.badgeAnchor[0]=(groupBounds.left-x)/scale;w.badgeAnchor[1]=(groupBounds.bottom-y)/scaleY;w.badge.setAlpha(alpha);
                }else{
                    w.badgeAnchor[0]=iconCard?w.canvasWidth/2f:0;w.badgeAnchor[1]=iconCard?w.canvasHeight/2f:w.canvasHeight;
                }
                w.getMatrix().mapPoints(w.badgeAnchor);badgeX=w.getLeft()+w.badgeAnchor[0]+dp(2);badgeY=w.getTop()+w.badgeAnchor[1]-badgeSize;
                if(iconCard){badgeX=w.getLeft()+w.badgeAnchor[0]-badgeSize/2f;badgeY=w.getTop()+w.badgeAnchor[1]-badgeSize/2f;}
            }
            boolean badgeInBounds=topRailMode
                    ?badgeX>=railLeft()-1&&badgeX+badgeSize<=railRight()+1
                    :badgeY>=presentedRailTop()&&badgeY+badgeSize<=presentedRailBottom();
            w.badge.setVisibility(badgeInBounds?View.VISIBLE:View.INVISIBLE);
            w.badge.setTranslationX(badgeX);w.badge.setTranslationY(badgeY);
        }
        if(!stageChromeReady()){
            if(addCard.getVisibility()!=View.INVISIBLE)addCard.setVisibility(View.INVISIBLE);
        }else if(railHiddenMode){
            if(addCard.getVisibility()!=View.GONE)addCard.setVisibility(View.GONE);
            positionTopRailHandle();
        }else{
            StageLayout.Bounds card=target(Math.max(1,slots.size()));
            FrameLayout.LayoutParams layout=(FrameLayout.LayoutParams)addCard.getLayoutParams();int width=Math.max(1,Math.round(card.width())),height=Math.max(1,Math.round(card.height()));
            if(layout.width!=width||layout.height!=height){
                layout.width=width;layout.height=height;addCard.setLayoutParams(layout);
                syncAddCardChrome(width,height);
            }
            addCardPose.apply(addCard,card.left,card.top,1,width,sideTilt(),presentedPerspectiveHorizon());
            if(topRail()){
                int clipLeft=Math.max(0,Math.min(width,(int)Math.ceil(railLeft()-card.left))),clipRight=Math.max(clipLeft,Math.min(width,(int)Math.floor(railRight()-card.left)));
                if(!addCardClipApplied||addCardClip.left!=clipLeft||addCardClip.top!=0||addCardClip.right!=clipRight||addCardClip.bottom!=height){
                    addCardClip.set(clipLeft,0,clipRight,height);
                    addCardClipApplied=true;
                    addCard.setClipBounds(addCardClip);
                }
                addCard.setVisibility(clipRight>clipLeft?View.VISIBLE:View.INVISIBLE);
                positionTopRailHandle();
            }else{
                int top=Math.max(0,Math.min(height,(int)Math.ceil(presentedRailTop()-card.top))),bottom=Math.max(top,Math.min(height,(int)Math.floor(presentedRailBottom()-card.top)));
                if(!addCardClipApplied||addCardClip.left!=0||addCardClip.top!=top||addCardClip.right!=width||addCardClip.bottom!=bottom){
                    addCardClip.set(0,top,width,bottom);
                    addCardClipApplied=true;
                    addCard.setClipBounds(addCardClip);
                }
                addCard.setVisibility(bottom>top?View.VISIBLE:View.INVISIBLE);
            }
        }
        parallelDividers.showDropTarget(null,null);
        parallelDividers.showAddTarget(null);
        parallelDividers.update(null,.5f,.5f,.5f);
        parallelWindowControls.update(null,java.util.Collections.emptyList(),java.util.Collections.emptyList(),false,-1);
        updateSplitDivider();
    }
    private void syncAddCardChrome(int width,int height){
        float uiDensity=getResources().getDisplayMetrics().density;
        if(addCardBackground!=null){
            addCardBackground.setCornerRadius(StageLayout.addCardCornerRadiusPx(width,height,uiDensity));
        }
        int badgeSize=StageLayout.addCardBadgeSizePx(width,height,uiDensity);
        if(addBadge!=null){
            FrameLayout.LayoutParams lp=(FrameLayout.LayoutParams)addBadge.getLayoutParams();
            if(lp.width!=badgeSize||lp.height!=badgeSize){lp.width=badgeSize;lp.height=badgeSize;addBadge.setLayoutParams(lp);}
        }
        if(addBadgeBackground!=null)addBadgeBackground.setCornerRadius(badgeSize*.5f);
        if(addBadgeIcon!=null){
            int iconSize=Math.max(1,Math.round(badgeSize*(20f/38f)));
            FrameLayout.LayoutParams lp=(FrameLayout.LayoutParams)addBadgeIcon.getLayoutParams();
            if(lp.width!=iconSize||lp.height!=iconSize){lp.width=iconSize;lp.height=iconSize;addBadgeIcon.setLayoutParams(lp);}
        }
    }
    private void applyParallelFrame(){
        for(AppWindow w:windows){
            w.syncContentCrop(false,0f,0f);
            w.badge.setVisibility(View.INVISIBLE);
            w.chrome.setVisibility(View.GONE);
            w.parallelHidden=parallelTile(w)<0;
            w.setImportantForAccessibility(w.parallelHidden?View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS:View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
            if(w==parallelDragWindow){
                applyParallelWindowPose(w);
                continue;
            }
            boolean hoverDim=dockDragging&&parallelDropTarget!=null
                    &&!ParallelSession.isInsertionTarget(parallelDropTarget)
                    &&!ParallelSession.ADD_NEW.equals(parallelDropTarget)
                    &&slots.card(w.id)!=null&&parallelDropTarget.equals(slots.card(w.id).id);
            w.setAlpha(w.parallelHidden?0:hoverDim?.82f:1f);
            if(w.parallelHidden){
                // TextureView keeps its attached buffer while another card occupies the tile.
                w.setTranslationX(-scene.getWidth()-w.canvasWidth);
                continue;
            }
            w.setTranslationZ(dp(4));
            w.syncClipBounds(false,0,0,0,0);
            applyParallelWindowPose(w);
        }
        addCard.setVisibility(View.INVISIBLE);
        updateParallelDividers(lastFrameNanos==0?parallelLayout(true):null);
        updateSplitDivider();
    }
    private void applyParallelWindowPose(AppWindow w){
        if(w.width.value>0&&w.height.value>0)w.pose.applyBounds(w,(float)w.x.value,(float)w.y.value,
                (float)w.width.value,(float)w.height.value,w.canvasWidth,w.canvasHeight);
        w.syncOutline();
    }
    private void updateParallelDividers(ParallelLayout geometry){
        updateParallelDropHighlight(geometry);
        parallelDividers.update(geometry,displayedFractions(true));
    }
    private void updateParallelDropHighlight(ParallelLayout geometry){
        int insertion=ParallelSession.insertionSlot(parallelDropTarget);
        int drop=insertion>=0?insertion:parallelTiles.indexOf(parallelDropTarget);
        StageLayout.Bounds dropBounds=ParallelSession.ADD_NEW.equals(parallelDropTarget)?parallelDropAddBounds()
                :(geometry==null||drop<0?null:geometry.tile(drop));
        StageLayout.Bounds addBounds=parallelDropSourceId==null||insertion>=0?null:parallelDropAddBounds();
        if(dockDragOverlay!=null&&dockDragOverlay.isActive()){
            parallelDividers.showDropTarget(null,null);
            parallelDividers.showAddTarget(null);
            dockDragOverlay.setDropTarget(dropBounds,parallelDropLabel);
            dockDragOverlay.setAddTarget(ParallelSession.ADD_NEW.equals(parallelDropTarget)?null:addBounds);
        }else{
            parallelDividers.showDropTarget(geometry==null||drop<0?null:geometry.tile(drop),parallelDropLabel);
            parallelDividers.showAddTarget(addBounds);
        }
        parallelWindowControls.update(insertion>=0?null:geometry,parallelTiles.visibleCardIds(),parallelSlotNames(),
                parallelMode()&&presentation.parallelControlsVisible(),focusedParallelTile());
    }
    private void updateSplitDivider(){
        if(splitDivider==null)return;AppWindow w=primary();WorkspaceCard card=w==null?null:slots.card(w.id);
        boolean visible=!parallelMode()&&card!=null&&card.apps.size()>1&&!card.effectiveFreeform()&&!resizing&&!canvasSettling()&&lastFrameNanos==0;
        if(!visible){splitDivider.setVisibility(View.GONE);splitDivider.cancel();return;}
        StageLayout canvas=canvasLayout();StageLayout.Bounds reference=canvas.canvasTarget(0,0),target=target(0);
        StageLayout.Bounds area=presentation.workspaceFullscreen()?StageLayout.mapMemberFill(target,reference,reference):StageLayout.mapMember(target,reference,reference);
        StageLayout.Bounds first=canvas.member(reference,0,card.weights,card.axis);
        boolean horizontal=first.height()==reference.height();float scale=horizontal?area.width()/reference.width():area.height()/reference.height();
        splitDivider.configure(card,area,horizontal,dp(4)*scale);splitDivider.setVisibility(View.VISIBLE);
    }
    private void beginRailDrag(boolean direct){
        if(!trackingRail||touchedSide==null||railDragArmed)return;
        railDragArmed=true;railDragDirect=direct;main.removeCallbacks(armRailDrag);
        for(AppWindow member:cardMembers(touchedSide))member.railDragging=true;
        touchedSide.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
    }
    private AppWindow sideWindowAt(float localX,float localY){
        if(slots==null||windows.isEmpty())return null;
        boolean topRailMode=topRail();
        float pad=Math.min(dp(4),layout().railGap()*.35f);
        if(topRailMode){
            if(localY<railTop()-pad||localY>railBottom()+dp(8))return null;
        }else{
            if(style.railRight?localX<scene.getWidth()-railWidth()-dp(8):localX>railWidth()+dp(8))return null;
        }
        for(AppWindow w:windows){
            if(w.removed||w.closing||slots.primaryCard(w.id)||slots.representative(w.id)!=w.id)continue;
            StageLayout.Bounds b=target(slots.slotOf(w.id));
            if(topRailMode){
                if(localX>=b.left-pad&&localX<=b.right+pad)return w;
            }else{
                if(localY>=b.top-pad&&localY<=b.bottom+pad)return w;
            }
        }
        return null;
    }
    private boolean closingCardExited(AppWindow w){
        WorkspaceCard card=slots.card(w.id);
        for(AppWindow other:windows){
            if(other.removed||!other.closing)continue;
            if(card!=null?slots.card(other.id)!=card:other!=w)continue;
            if(!closingWindowExited(other))return false;
        }
        return true;
    }
    private boolean closingWindowExited(AppWindow w){
        if(!w.sweep.moving()&&!w.sweepY.moving())return true;
        if(topRail())return w.y.value+w.sweepY.value+w.height.value<=-dp(4);
        if(w.sweep.target<0)return w.x.value+w.sweep.value+w.width.value<=-dp(4);
        if(w.sweep.target>0&&scene!=null)return w.x.value+w.sweep.value>=scene.getWidth()+dp(4);
        return false;
    }
    private void launchRailDismiss(List<AppWindow> members,boolean topRailMode,boolean clearDrag){
        float exitDir=topRailMode?-1f:(railGesture.dx!=0f?Math.signum(railGesture.dx):(style.railRight?1f:-1f));
        double rawVel=topRailMode?railGesture.velocityY():railGesture.velocityX();
        double speed=rawVel*exitDir>0?Math.max(dp(900),Math.min(dp(3200),Math.abs(rawVel))):dp(900);
        double exitVel=exitDir*speed;
        for(AppWindow member:members){
            if(clearDrag)member.railDragging=false;
            member.closing=true;
            if(topRailMode){
                member.sweep.target(0);
                member.sweepY.velocity=exitVel;
                member.sweepY.target(-(gestureHeight+dp(48)));
            }else{
                member.sweep.velocity=exitVel;
                member.sweep.target(exitDir*(gestureWidth+dp(48)));
                member.sweepY.target(0);
            }
        }
        startAnimation();
    }
    private void updateRailDismissHaptic(boolean pastThreshold){
        if(pastThreshold&&!railDismissHapticTriggered&&touchedSide!=null){
            railDismissHapticTriggered=true;
            touchedSide.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
        }else if(!pastThreshold&&railDismissHapticTriggered){
            railDismissHapticTriggered=false;
        }
    }
    private static double clampVelocity(float velocity,float limit){
        return Math.max(-limit,Math.min(limit,velocity));
    }
    private boolean handleRailTouch(AppWindow window,MotionEvent event){
        return handleRailTouch(window,event,false);
    }
    private boolean handleRailTouch(AppWindow window,MotionEvent event,boolean adding){
        if(ending||resizing||railHidden())return false;
        boolean topRailMode=topRail();
        int action=event.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN){
            if(window!=null&&(window.closing||slots.primaryCard(window.id)))return false;
            scene.getLocationOnScreen(railOrigin);
            float localX=event.getRawX()-railOrigin[0],localY=event.getRawY()-railOrigin[1];
            if(localY<railTop()||localY>railBottom())return false;
            if(topRailMode&&(localX<railLeft()||localX>railRight()))return false;
            touchedSide=window;touchedAddCard=adding;trackingRail=true;gestureOffset=railOffset;railDismissHapticTriggered=false;
            StageLayout.Bounds cardBounds=window==null?null:target(slots.slotOf(window.id));
            gestureWidth=cardBounds==null?0:cardBounds.width();
            gestureHeight=cardBounds==null?0:cardBounds.height();
            View decor=getWindow().getDecorView();
            decor.getLocationOnScreen(railOrigin);
            gestureWindowLeft=railOrigin[0];
            gestureWindowRight=gestureWindowLeft+decor.getWidth();
            gestureWindowTop=railOrigin[1];
            railGesture.begin(event.getRawX(),event.getRawY(),event.getEventTime());railDragArmed=false;railDragDirect=false;main.removeCallbacks(armRailDrag);if(window!=null)main.postDelayed(armRailDrag,450);return true;
        }
        if(!trackingRail)return true;
        if(action==MotionEvent.ACTION_POINTER_DOWN)action=MotionEvent.ACTION_CANCEL;
        boolean canScroll=layout().railScrollable();
        if(action==MotionEvent.ACTION_MOVE){
            int history=event.getHistorySize();
            if(history>0){
                float rawOffsetX=event.getRawX()-event.getX(),rawOffsetY=event.getRawY()-event.getY();
                for(int i=0;i<history;i++){
                    railGesture.sample(event.getHistoricalX(i)+rawOffsetX,event.getHistoricalY(i)+rawOffsetY,event.getHistoricalEventTime(i));
                }
            }
        }
        railGesture.move(event.getRawX(),event.getRawY(),event.getEventTime(),canScroll,topRailMode);
        boolean towardMain=topRailMode?railGesture.towardMainTopRail():railGesture.towardMain(style.railRight);
        if(action==MotionEvent.ACTION_MOVE&&!railDragArmed&&touchedSide!=null&&towardMain)beginRailDrag(true);
        if(action==MotionEvent.ACTION_MOVE){
            if(railDragArmed&&touchedSide!=null){
                float progress=topRailMode?railGesture.mergeProgressTopRail(layout().railHeight()):railGesture.mergeProgress(railWidth(),style.railRight);
                for(AppWindow member:cardMembers(touchedSide)){
                    member.sweep.snap(railGesture.dx);member.sweepY.snap(railGesture.dy);
                    WorkspaceCard card=slots.card(member.id);boolean flatGroup=card.effectiveFreeform();
                    float tilt=flatGroup?0:sideTilt();
                    member.tilt.snap(tilt*(1-progress));
                }
                applyFrame();return true;
            }
            if(!railGesture.tap())main.removeCallbacks(armRailDrag);
            if(topRailMode){
                if(railGesture.axis==RailGesture.HORIZONTAL){railOffset=gestureOffset-railGesture.dragDx();arrange(false);}
                else if(railGesture.axis==RailGesture.VERTICAL&&railGesture.lockedOutwardTopRail()&&touchedSide!=null){
                    float drag=railGesture.dragDy();
                    float display=drag>0f?drag*.2f:drag;
                    for(AppWindow member:cardMembers(touchedSide))member.sweepY.snap(display);
                    updateRailDismissHaptic(railGesture.pastDismissTopRail(gestureHeight,dp(40),gestureWindowTop));
                    applyFrame();
                }
            }else{
                if(railGesture.axis==RailGesture.VERTICAL){railOffset=gestureOffset-railGesture.dragDy();arrange(false);}
                else if(railGesture.axis==RailGesture.HORIZONTAL&&touchedSide!=null){
                    float drag=railGesture.dragDx();
                    float display=railGesture.lockedOutward(style.railRight)&&((style.railRight&&drag<0f)||(!style.railRight&&drag>0f))?drag*.2f:drag;
                    for(AppWindow member:cardMembers(touchedSide))member.sweep.snap(display);
                    updateRailDismissHaptic(railGesture.pastDismiss(gestureWidth,dp(44),gestureWindowLeft,gestureWindowRight));
                    applyFrame();
                }
            }
        }else if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){
            main.removeCallbacks(armRailDrag);
            railDismissHapticTriggered=false;
            float flingVelocity=dp(260);
            if(railDragArmed){
                AppWindow dragged=touchedSide;boolean direct=railDragDirect;railDragArmed=false;railDragDirect=false;trackingRail=false;touchedSide=null;touchedAddCard=false;
                if(dragged!=null){
                    List<AppWindow> members=cardMembers(dragged);scene.getLocationOnScreen(railOrigin);
                    float x=event.getRawX()-railOrigin[0],y=event.getRawY()-railOrigin[1];
                    boolean drop=action==MotionEvent.ACTION_UP&&(topRailMode?y>railBottom():(style.railRight?x<scene.getWidth()-railWidth():x>railWidth()));
                    boolean outward=topRailMode?railGesture.dy<0f:(style.railRight?railGesture.dx>0f:railGesture.dx<0f);
                    boolean dismiss=action==MotionEvent.ACTION_UP&&(direct||outward)&&(topRailMode
                            ?railGesture.dismissTopRail(gestureHeight,dp(40),gestureWindowTop,flingVelocity)
                            :railGesture.dismiss(gestureWidth,dp(44),gestureWindowLeft,gestureWindowRight,flingVelocity));
                    if(drop){
                        resumeRailCard(dragged,()->{
                            for(AppWindow member:members){member.sweep.target(0);member.sweepY.target(0);}
                            liveReflow=true;slots.mergeIntoPrimary(dragged.id);groupChanged();
                        },()->{for(AppWindow member:members){member.sweep.target(0);member.sweepY.target(0);}arrange(true);});
                    }else if(dismiss){
                        launchRailDismiss(members,topRailMode,true);
                    }else{
                        for(AppWindow member:members){member.sweep.target(0);member.sweepY.target(0);}arrange(true);
                    }
                }
                return true;
            }
            AppWindow chosen=touchedSide;boolean addChosen=touchedAddCard;trackingRail=false;touchedSide=null;touchedAddCard=false;
            if(chosen!=null){
                boolean outward=topRailMode?railGesture.dy<0f:(style.railRight?railGesture.dx>0f:railGesture.dx<0f);
                boolean dismiss=action==MotionEvent.ACTION_UP&&outward&&(topRailMode
                        ?railGesture.dismissTopRail(gestureHeight,dp(40),gestureWindowTop,flingVelocity)
                        :railGesture.dismiss(gestureWidth,dp(44),gestureWindowLeft,gestureWindowRight,flingVelocity));
                if(dismiss){
                    launchRailDismiss(cardMembers(chosen),topRailMode,false);
                }else if(action==MotionEvent.ACTION_UP&&railGesture.tap()){
                    chosen.performClick();
                }else{
                    double vx=clampVelocity(railGesture.velocityX(),dp(1200));
                    double vy=clampVelocity(railGesture.velocityY(),dp(1200));
                    for(AppWindow member:cardMembers(chosen)){
                        if(topRailMode){if(Math.abs(member.sweepY.value)>.5)member.sweepY.velocity=vy;}
                        else{if(Math.abs(member.sweep.value)>.5)member.sweep.velocity=vx;}
                        member.sweep.target(0);member.sweepY.target(0);
                    }
                    startAnimation();
                }
            }
            else if(addChosen&&action==MotionEvent.ACTION_UP&&railGesture.tap())addCard.performClick();
            if(railGesture.axis==(topRailMode?RailGesture.HORIZONTAL:RailGesture.VERTICAL))saveState();
            adaptFullscreenPrimary();
        }
        return true;
    }
    private AppWindow primary(){for(AppWindow w:windows)if(w.id==slots.primary())return w;return null;}
    private AppWindow inputTarget(){
        AppWindow current=primary();
        if(!parallelMode())return current;
        if(parallelFocus!=null&&parallelTile(parallelFocus)>=0)return parallelInputReady(parallelFocus)?parallelFocus:null;
        if(parallelInputReady(current))return current;
        for(AppWindow w:windows)if(parallelInputReady(w))return w;
        return null;
    }
    private boolean parallelInputReady(AppWindow w){
        return w!=null&&!w.removed&&!w.closing&&w.ready&&w.display>0&&parallelTile(w)>=0&&!railNeedsResume(w);
    }
    private void focusInputTarget(){
        AppWindow w=inputTarget();
        try{
            if(w!=null&&w.ready&&!stageSurfaceBlocksInput(w)&&!railNeedsResume(w)&&service!=null){
                service.focusLiveWindow(w.display,session);
                focusGate.recordFocusRequested(w.display);
            }else if(service!=null){
                service.focusLiveWindow(0,session);
                focusGate.recordFocusRequested(0);
            }else focusGate.invalidate();
        }catch(Exception e){focusGate.invalidate();notice("输入连接中断");}
    }
    private void focusPicker(){focusGate.recordFocusRequested(0);try{if(service!=null)service.focusLiveWindow(0,session);}catch(Exception ignored){}}
    private void sendBack(){sendBack(inputTarget());}
    private void sendBack(AppWindow w){
        if(w==null||w.removed||w.closing||!w.ready||stageSurfaceBlocksInput(w)||railNeedsResume(w)||service==null)return;w.cancelTouch();
        activityProbe.markActive(SystemClock.uptimeMillis());
        if(BuildConfig.DEBUG)getSharedPreferences("workspace",MODE_PRIVATE).edit().putInt("back_requests",++backRequests).putInt("back_display",w.display).apply();
        IWorkbenchService remote=service;int display=w.display;
        worker.execute(()->{try{Bundle result=remote.backLiveWindow(display,session);main.post(()->{if(!ending){focusCurrent();scheduleImeProbe(w,160);if(result.getBoolean(LiveInputCompatibility.SECURE_INPUT_BLOCKED))showSecureInputGuide();else if(!result.getBoolean("success"))Toast.makeText(this,"返回未完成，请重试",Toast.LENGTH_SHORT).show();}});}
            catch(Exception error){main.post(()->{if(!ending)notice("返回连接中断");});}});
    }
    private boolean inputGuideShown,inputStatusRunning,inputStatusVerified;
    private void checkInputStatus(){
        IWorkbenchService remote=service;
        if(remote==null||ending||inputGuideShown||inputStatusRunning||inputStatusVerified)return;
        inputStatusRunning=true;
        try{worker.execute(()->{
            try{
                Bundle status=remote.liveInputStatus(session);
                main.post(()->{
                    inputStatusRunning=false;
                    if(ending||service!=remote)return;
                    if(status!=null&&status.getBoolean(LiveInputCompatibility.SECURE_INPUT_NOT_NEEDED))inputStatusVerified=true;
                    if(status!=null&&status.getBoolean(LiveInputCompatibility.SECURE_INPUT_BLOCKED))showSecureInputGuide();
                });
            }catch(Exception error){android.util.Log.w("WorkbenchScene","Input status check failed",error);main.post(()->inputStatusRunning=false);}
        });}catch(RuntimeException error){inputStatusRunning=false;android.util.Log.w("WorkbenchScene","Input status scheduling failed",error);}
    }
    private void showSecureInputGuide(){
        if(ending||inputGuideShown)return;
        inputGuideShown=true;
        WorkbenchDialog dialog=new WorkbenchDialog(this,"系统阻止了应用输入","小米需要允许调试安全设置",420);
        TextView detail=WorkbenchUi.text(dialog.getContext(),"应用画面可以正常显示，但系统会拦截点按、滑动和返回。请在开发者选项中开启“USB 调试（安全设置）”（允许通过 USB 调试修改权限或模拟点击），再返回工作台重试。\n\n无线调试、USB 调试和非 Root 的 Shizuku 都需要此开关。这是小米的系统安全要求，应用无法代为开启。",14,WorkbenchUi.INK);
        detail.setPadding(dp(12),0,dp(12),dp(4));dialog.body.addView(detail);
        dialog.action("打开开发者选项",true,()->dialog.runAfterDismiss(this::openDeveloperSettings));
        dialog.action("知道了",false,dialog::dismiss);
        showWorkbenchDialog(dialog);
    }
    private void openDeveloperSettings(){
        externalPicker=true;
        try{startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));}
        catch(Exception error){externalPicker=false;notice("无法打开开发者选项，请在系统设置中手动进入");}
    }
    private void backFromGesture(){
        if(parallelWindowControls!=null&&parallelWindowControls.cancelSlotPick(true))return;
        if(dockPopover!=null&&dockPopover.dismiss())return;
        if(activeDialog!=null&&activeDialog.isShowing()){
            if(BuildConfig.DEBUG)getSharedPreferences("workspace",MODE_PRIVATE).edit().putString("last_back_event","DIALOG_BACK").apply();
            activeDialog.onBackPressed();
        }else{setParallelControlsVisible(false);sendBack();}
    }
    @Override public void onBackPressed(){if(backGesture!=null)backGesture.systemBack();else sendBack();}
    @Override public void onWindowFocusChanged(boolean hasFocus){
        super.onWindowFocusChanged(hasFocus);
        focusGate.invalidate();
        if(StageReclaimPolicy.shouldResumeOnWindowFocus(
                hasFocus,ending,stopped,paused,service!=null,stageSurfacesParked,stageSurfaceResumePending)){
            restoreStageSurfaces(null,0);
        }else if(StageReclaimPolicy.shouldResumeOnWindowFocus(
                hasFocus,ending,stopped,paused,service!=null,stageReclaimPending,stageReclaimRunning)){
            reconcileStageTasks(null,0);
        }
    }
    @Override public boolean dispatchTouchEvent(MotionEvent event){
        int action=event.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN)touchForwardedDown=false;
        if(action==MotionEvent.ACTION_DOWN||action==MotionEvent.ACTION_MOVE||action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){
            long now=SystemClock.uptimeMillis();
            if(action==MotionEvent.ACTION_DOWN)activityProbe.markActive(now);
            if(action!=MotionEvent.ACTION_MOVE||now-lastRefreshTouchAt>=250L){
                lastRefreshTouchAt=now;
                refreshRatePolicy.onInteraction(now);
                syncHostRefreshRate(false);
            }
            if(action==MotionEvent.ACTION_DOWN||action==MotionEvent.ACTION_MOVE){
                loads.interaction(now);
                if(!parallelMode()&&(action==MotionEvent.ACTION_DOWN||now-lastDockInteractAt>=120L)){
                    lastDockInteractAt=now;
                    dockVisibility.interact();
                }
            }
        }
        if(action==MotionEvent.ACTION_DOWN&&presentation.parallelControlsVisible()&&activeDialog==null
                &&(dockPopover==null||!dockPopover.isShowing())){
            float x=event.getRawX(),y=event.getRawY();
            if(!hitsControl(dock,x,y)&&!hitsControl(parallelTools,x,y)&&!hitsControl(powerOverlay,x,y)&&!parallelWindowControls.hitsAction(x,y))setParallelControlsVisible(false);
        }
        boolean handled=parallelEdgeGesture.dispatch(event,parallelEdgeAvailable(),
                dispatchStageTouchRef);
        boolean proxied=touchLayer!=null&&touchLayer.isDispatching();
        if(action==MotionEvent.ACTION_DOWN&&!touchForwardedDown&&!proxied)focusGate.invalidate();
        return handled;
    }
    private boolean dispatchStageTouch(MotionEvent event){
        return touchGestures==null?dispatchBackTouch(event):touchGestures.dispatch(event,dispatchBackTouchRef);
    }
    private boolean hitsControl(View control,float x,float y){
        if(control==null||!control.isShown())return false;
        control.getLocationOnScreen(controlLocation);
        return x>=controlLocation[0]&&x<controlLocation[0]+control.getWidth()
                &&y>=controlLocation[1]&&y<controlLocation[1]+control.getHeight();
    }
    private boolean dispatchBackTouch(MotionEvent event){return backGesture==null?super.dispatchTouchEvent(event):backGesture.dispatch(event,superDispatchTouchRef);}
    private void windowMenu(){
        AppWindow w=inputTarget();boolean multiMember=w!=null&&slots.card(w.id).apps.size()>1;
        String currentCardId=w!=null&&slots.card(w.id)!=null?slots.card(w.id).id:null;
        boolean showPairAxis=parallelMode()&&parallelTiles.size()>=2;
        View anchor=parallelMode()?dock.parallelMenuAnchor():topHandleMenu()?topRailHandle:presentation.immersive()?restoreButton:toolbar.menuAnchor();
        long[] systemMemory=systemMemoryKb();
        PowerMonitorPolicy.Snapshot powerSnapshot=powerMonitor.latest();
        WorkbenchDialog dialog=StageMenu.create(this,anchor,w==null?null:w.name,
                StageMenuPresentation.memorySummary(systemMemory[0],systemMemory[1],memoryReport!=null),
                PowerMonitorPolicy.compactSummary(powerSnapshot),PowerOverlayView.textColorFor(powerSnapshot),
                presentation.workspaceFullscreen(),multiMember,
                railActivity.effectiveKeepActive(),!parallelMode(),!parallelMode(),parallelMode(),showPairAxis,keepScreenOnEnabled,railHidden(),powerOverlayEnabled,new StageMenu.Actions(){
            public void multitask(){applyAppearance(style,!parallelMode());}
            public void freeform(){arrangementPanel();}
            public void railActivity(){
                railActivityFailed=false;
                railActivity.setKeepActive(!railActivity.keepActive());saveMenuPreferences();
                if(railActivity.keepActive())enqueueDeferredWindows();
                syncRailActivity();
            }
            public void pairAxis(){showParallelPairLayout();}
            public void focusWorkbench(){if(w!=null){slots.select(w.id);applyAppearance(style,false);}}
            public void replaceTile(){if(currentCardId!=null)pickApp(currentCardId);else pickApp();}
            public void keepScreenOn(){
                keepScreenOnEnabled=!keepScreenOnEnabled;saveMenuPreferences();syncKeepScreenOn();
                notice(keepScreenOnEnabled?"已开启屏幕常亮":"已关闭屏幕常亮");
            }
            public void powerOverlay(){setPowerOverlayEnabled(!powerOverlayEnabled,true);}
            public void toggleRailVisibility(){setRailHidden(!railHidden());}
            public void dock(){dockSettings();}public void shortcuts(){showShortcuts();}
            public void back(){if(w!=null)sendBack(w);}public void fullscreen(){setFullscreen(!presentation.workspaceFullscreen());}
            public void combinations(){manageWorkspaces();}public void appearance(){editStyle();}public void split(){editGroup();}
            public void newWindow(){if(w!=null)newInstance(w);}
            public void memory(){showMemory();}public void remove(){if(w!=null)StageActivity.this.remove(w);}public void exit(){returnHome();}
        },presentation.parallelControlsVisible()?()->setParallelControlsVisible(false):null,
                "轻点悬浮球打开");
        stageMenuDialog=dialog;showWorkbenchDialog(dialog);renderMemory();renderPower();scheduleMemory(MemorySamplingPolicy.Trigger.OPEN,false);schedulePower(true);
    }
    private void setParallelControlsVisible(boolean visible){
        if(!presentation.setParallelControlsVisible(visible))return;
        refreshDock();
        updateParallelDropHighlight(lastFrameNanos==0?parallelLayout(true):null);
        getSharedPreferences("workspace",MODE_PRIVATE).edit().putBoolean("live_parallel_controls_collapsed",!visible).apply();
    }
    private void toggleParallelEdge(){
        if(!parallelMode())return;
        presentation.toggleParallelEdge();
        if(presentation.parallelEdgeHidden()){
            setParallelControlsVisible(false);
            notice("已隐藏触动条，从左侧中段向右滑唤出");
        }else notice("已恢复左侧触动条");
        previewParallelEdge(0);
        syncParallelEdgeGesture();
        getSharedPreferences("workspace",MODE_PRIVATE).edit()
                .putBoolean("live_parallel_edge_hidden",presentation.parallelEdgeHidden()).apply();
    }
    private boolean parallelEdgeAvailable(){
        return false;
    }
    private void syncParallelEdgeGesture(){
        parallelEdgeGesture.cancel();
        parallelEdgeGesture.updateExclusion(false);
        syncTouchLayer();
    }
    private void syncTouchLayer(){
        if(touchLayer==null)return;
        boolean interactive=!ending&&!paused&&!stopped&&!externalPicker&&activeDialog==null;
        touchLayer.setInteractive(interactive);
        if(parallelEdgeGesture!=null)touchLayer.setSystemGestureExclusionRects(parallelEdgeGesture.exclusionRects());
    }
    private void previewParallelEdge(float progress){
        parallelEdgeProgress=0;
        boolean shown=parallelMode()&&!presentation.parallelControlsVisible()&&parallelDragWindow==null
                &&(parallelWindowControls==null||!parallelWindowControls.isPickingSlot());
        parallelTools.setVisibility(shown?View.VISIBLE:View.GONE);
        parallelTools.setAlpha(.92f);
    }
    private void setParallelPairAxis(int axis){
        if(!parallelMode()||!presentation.setParallelPairAxis(axis))return;
        setParallelControlsVisible(false);
        cancelPresentationTouches();liveReflow=true;layoutDirty=true;relayout(true);
    }
    private void setFullscreen(boolean value){
        if(ending||presentation.workspaceFullscreen()==value)return;
        if(value&&primary()==null){pickApp();return;}
        splitDivider.cancel();
        splitPreview=null;splitCommitting=false;
        boolean scheduleLayout=!fullscreenMotion.waitingForLayout();
        fullscreenMotion.begin(value,scene.getLeft(),scene.getTop(),railTop(),railBottom());
        cancelPresentationTouches();
        presentation.setWorkspaceFullscreen(value);
        saveMenuPreferences();
        updatePresentation(scheduleLayout);
    }
    private void cancelPresentationTouches(){
        focusGate.invalidate();
        dismissDockInteraction();
        if(parallelDragWindow!=null)endParallelTileDrag(0,0,false);
        if(parallelWindowControls!=null)parallelWindowControls.cancelSlotPick(false);
        cancelParallelResize();
        parallelEdgeGesture.cancel();
        if(backGesture!=null)backGesture.cancel();trackingRail=false;touchedSide=null;touchedAddCard=false;railDismissHapticTriggered=false;railDragArmed=false;railDragDirect=false;main.removeCallbacks(armRailDrag);
        for(AppWindow w:new ArrayList<>(windows)){
            w.cancelTouch();w.railDragging=false;
            if(w.closing){remove(w);continue;}
            w.x.value+=w.sweep.value;w.x.velocity+=w.sweep.velocity;w.sweep.snap(0);
            w.y.value+=w.sweepY.value;w.y.velocity+=w.sweepY.velocity;w.sweepY.snap(0);
        }
    }
    private void updatePresentation(boolean scheduleLayout){
        railActivity.invalidate();
        WindowInsets insets=scene.getRootWindowInsets();
        if(insets!=null){
            android.graphics.Rect bounds=getWindowManager().getCurrentWindowMetrics().getBounds();
            fullscreenInsets=InsetBackdropHost.safeInsets(insets,bounds.width(),bounds.height(),getResources().getDisplayMetrics().density);
        }
        updateStageControls();
        configureFullscreenWindow();layoutDirty=true;
        // Both directions can change the scene origin. Retarget after its new bounds are known.
        if(scheduleLayout)scene.getViewTreeObserver().addOnPreDrawListener(fullscreenLayout);
        scene.requestLayout();refreshDock();focusCurrent();
    }
    private boolean layoutFullscreenFrame(){
        scene.getViewTreeObserver().removeOnPreDrawListener(fullscreenLayout);
        if(ending){fullscreenMotion.cancelLayout();return true;}
        AppWindow current=primary();
        fullscreenContentCard=current==null?null:slots.card(current.id).id;
        int dx=fullscreenMotion.shiftX(scene.getLeft()),dy=fullscreenMotion.shiftY(scene.getTop());
        boolean animate=fullscreenMotion.layoutApplied(dy,railTop(),railBottom())&&!paused&&!stopped;
        for(AppWindow w:windows){
            w.x.value+=dx;w.x.target+=dx;
            w.y.value+=dy;w.y.target+=dy;
        }
        applyingFullscreenLayout=true;
        try{
            relayout(animate);
            for(AppWindow w:windows)w.commitCanvasFrame();
            applyFrame();
        }finally{applyingFullscreenLayout=false;}
        return true;
    }
    private void finishFullscreenContent(){
        if(fullscreenContentCard==null||fullscreenMotion.waitingForLayout())return;
        for(AppWindow w:windows){
            WorkspaceCard card=slots.card(w.id);
            if(w.requestedCanvas!=null&&card!=null&&fullscreenContentCard.equals(card.id))return;
        }
        fullscreenContentCard=null;
    }
    private float presentedRailTop(){return fullscreenMotion.railTop(railTop());}
    private float presentedRailBottom(){return fullscreenMotion.railBottom(railBottom());}
    private float presentedPerspectiveHorizon(){return (presentedRailTop()+presentedRailBottom())/2f;}
    private boolean stepFullscreenChrome(double dt){
        if(!fullscreenMotion.active())return false;
        boolean moving=fullscreenMotion.step(dt);
        renderFullscreenChrome();
        return moving;
    }
    private void finishFullscreenChrome(){
        if(!fullscreenMotion.active())return;
        fullscreenMotion.finish();
        renderFullscreenChrome();
    }
    private void renderFullscreenChrome(){
        boolean fullscreen=presentation.immersive(),transitioning=fullscreenMotion.active();
        boolean topHandleMode=topHandleMenu();
        float full=fullscreenMotion.progress(),normal=1-full;
        boolean interactive=!fullscreen;
        float toolbarInset=transitioning&&fullscreen?fullscreenInsets.top:0;
        float dockInset=transitioning&&fullscreen?fullscreenInsets.bottom:0;
        float restoreInset=transitioning&&!fullscreen?fullscreenInsets.bottom:0;
        float distance=dp(10);
        if(topHandleMode){
            renderChrome(toolbar,false,0,0);
            toolbar.setChromeInteractive(false);
            renderChrome(restoreButton,false,0,0);
            setChromeButtonInteractive(restoreButton,false);
            if(topRailHandle!=null){
                topRailHandle.setAlpha(1f);
                topRailHandle.setVisibility(View.VISIBLE);
                setChromeButtonInteractive(topRailHandle,true);
                positionTopRailHandle();
            }
        }else{
            if(topRailHandle!=null){
                topRailHandle.setVisibility(View.GONE);
                setChromeButtonInteractive(topRailHandle,false);
            }
            renderChrome(toolbar,interactive||transitioning,normal,toolbarInset-full*distance);
            toolbar.setChromeInteractive(interactive);
            if(scene.getWidth()>0){
                float toolbarX=style.railRight?scene.getWidth()-toolbar.getLayoutParams().width:0;
                if(transitioning&&fullscreen)toolbarX+=style.railRight?-fullscreenInsets.right:fullscreenInsets.left;
                toolbar.setTranslationX(toolbarX);
            }
            renderChrome(restoreButton,fullscreen||transitioning,full,restoreInset+normal*distance);
            setChromeButtonInteractive(restoreButton,fullscreen);
            restoreButton.setTranslationX(transitioning&&!fullscreen?-fullscreenInsets.left:0);
        }
        boolean showDock=interactive&&dockShown,showReveal=interactive&&dockVisibility.revealAvailable();
        renderChrome(dock,showDock||transitioning&&dockShown,normal,full*distance-dockInset);
        dock.setChromeInteractive(showDock);
        renderChrome(dockReveal,showReveal||transitioning&&dockVisibility.revealAvailable(),normal,full*distance-dockInset);
        setChromeButtonInteractive(dockReveal,showReveal);
        float dockX=transitioning&&fullscreen?(fullscreenInsets.left-fullscreenInsets.right)/2f:0;
        dock.setTranslationX(dockX);
        if(dockReveal!=null)dockReveal.setTranslationX(dockX);
    }
    private static void renderChrome(View view,boolean visible,float alpha,float translationY){
        if(view==null)return;
        view.setAlpha(alpha);
        view.setTranslationY(translationY);
        view.setVisibility(visible?View.VISIBLE:View.GONE);
    }
    private static void setChromeButtonInteractive(View button,boolean interactive){
        if(button==null||button.isClickable()==interactive)return;
        button.setClickable(interactive);
        button.setFocusable(interactive);
        button.setImportantForAccessibility(interactive?View.IMPORTANT_FOR_ACCESSIBILITY_AUTO:View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }
    private void configureFullscreenWindow(){
        getWindow().setDecorFitsSystemWindows(false);
        WindowManager.LayoutParams attributes=getWindow().getAttributes();
        // Keep cutout policy constant so fullscreen does not change the host configuration.
        attributes.layoutInDisplayCutoutMode=WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        refreshRatePolicy.setMaxRefreshRate(LiveDisplay.preferredRefreshRate(getDisplay()));
        long now=SystemClock.uptimeMillis();
        boolean activeMotion=isHostMotionActive();
        float targetRate=paused||stopped||ending?0f:refreshRatePolicy.targetRefreshRate(now,activeMotion);
        attributes.preferredRefreshRate=targetRate;
        appliedRefreshRate=targetRate;
        getWindow().setAttributes(attributes);
        scheduleRefreshRateRelax(now,activeMotion);
        WindowInsetsController controller=getWindow().getInsetsController();
        if(controller!=null){
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if(presentation.immersive())controller.hide(WindowInsets.Type.systemBars());else controller.show(WindowInsets.Type.systemBars());
        }
        backdropHost.fullscreen(presentation.immersive());
    }
    private boolean isHostMotionActive(){
        return animating||frameMoving||fullscreenMotion.active()||trackingRail||dockDragging
                ||movingWindow!=null||(splitDivider!=null&&splitDivider.dragging());
    }
    private void noteLiveFrameRate(){
        long now=SystemClock.uptimeMillis();
        if(now-lastRefreshFrameCheckAt<StageRefreshRatePolicy.FRAME_SAMPLE_WINDOW_MS)return;
        lastRefreshFrameCheckAt=now;
        if(refreshRatePolicy.observeFrames(now,totalLiveFrames))syncHostRefreshRate(false);
    }
    private void syncHostRefreshRate(boolean force){
        android.view.Window window=getWindow();
        if(window==null)return;
        long now=SystemClock.uptimeMillis();
        boolean activeMotion=isHostMotionActive();
        float targetRate=paused||stopped||ending?0f:refreshRatePolicy.targetRefreshRate(now,activeMotion);
        if(force||Math.abs(appliedRefreshRate-targetRate)>=0.01f){
            appliedRefreshRate=targetRate;
            WindowManager.LayoutParams attributes=window.getAttributes();
            if(Math.abs(attributes.preferredRefreshRate-targetRate)>=0.01f){
                attributes.preferredRefreshRate=targetRate;
                window.setAttributes(attributes);
            }
        }
        scheduleRefreshRateRelax(now,activeMotion);
    }
    private void scheduleRefreshRateRelax(long now,boolean activeMotion){
        main.removeCallbacks(relaxRefreshRate);
        if(paused||stopped||ending||appliedRefreshRate<=0f)return;
        long delay=refreshRatePolicy.nextRelaxDelayMs(now,activeMotion);
        if(delay>=0L)main.postDelayed(relaxRefreshRate,delay+16L);
    }
    private void positionRestore(WindowInsets insets){
        android.graphics.Insets cutout=insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout());
        FrameLayout.LayoutParams layout=(FrameLayout.LayoutParams)restoreButton.getLayoutParams();
        int bottom=cutout.bottom+dp(8),left=cutout.left+dp(8),right=cutout.right+dp(8);
        int dockSafeBottom=0;
        if(parallelMode()){
            android.graphics.Insets systemSpace=insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()|WindowInsets.Type.displayCutout());
            FrameLayout.LayoutParams sceneInsets=(FrameLayout.LayoutParams)scene.getLayoutParams();
            // Keep tap targets centered above Home's gesture region, and the complete bar
            // above any actual system navigation buttons or cutout.
            int touchBottom=insets.getMandatorySystemGestureInsets().bottom-dp(22);
            dockSafeBottom=Math.max(0,Math.max(systemSpace.bottom,touchBottom)-sceneInsets.bottomMargin);
            left=dp(8)+Math.max(0,systemSpace.left-sceneInsets.leftMargin);
            right=dp(8)+Math.max(0,systemSpace.right-sceneInsets.rightMargin);
            FrameLayout.LayoutParams tools=(FrameLayout.LayoutParams)parallelTools.getLayoutParams();
            int handleBottom=dp(2)+dockSafeBottom;
            if(tools.bottomMargin!=handleBottom){
                tools.bottomMargin=handleBottom;parallelTools.setLayoutParams(tools);
            }
        }
        if(layout.bottomMargin!=bottom||layout.leftMargin!=left){
            layout.bottomMargin=bottom;layout.leftMargin=left;restoreButton.setLayoutParams(layout);
        }
        if(topHandleMenu())positionTopRailHandle();
        if(dock!=null){
            FrameLayout.LayoutParams dockParams=(FrameLayout.LayoutParams)dock.getLayoutParams();
            int dockBottom=dp(StageLayout.DOCK_INSET_DP)-dockParams.height+dockSafeBottom;
            int dockSide=parallelMode()?Math.max(left,right)+dp(16):dp(24);
            if(dockParams.bottomMargin!=dockBottom||dockParams.leftMargin!=dockSide||dockParams.rightMargin!=dockSide){
                dockParams.bottomMargin=dockBottom;dockParams.leftMargin=dockParams.rightMargin=dockSide;dock.setLayoutParams(dockParams);
            }
        }
    }
    private void remove(AppWindow w){
        if(w.removed)return;
        if(parallelSelection!=null&&parallelSelection.window()==w)parallelSelection=null;
        if(parallelFocus==w){keyboard.release(service,session);parallelFocus=null;}
        int previousPrimary=slots.primary();
        stageSurfaceFailures.remove(w.display);
        if(deferredStageSelection==w){deferredStageSelection=null;deferredStageSelectionAfter=null;}
        railActivity.invalidate();railActivity.forget(w.display);railActivityFailed=false;liveReflow=true;
        w.clearRailFrame();
        w.removed=true;if(w.load!=null){loads.cancel(w.load,android.os.SystemClock.uptimeMillis());w.load=null;}w.cancelTouch();canvasBudget.release(w.id);windows.remove(w);slots.remove(w.id);layoutDirty=true;scene.removeView(w);scene.removeView(w.badge);scene.removeView(w.chrome);
        if(pendingSelection==w.id)pendingSelection=-1;
        if(touchedSide==w){touchedSide=null;trackingRail=false;}
        // Fork change: resolve the previously focused surviving app before dropping this one from
        // the history, then make it primary so focus returns there instead of an arbitrary card.
        java.util.List<Integer> survivingIds=new ArrayList<>();for(AppWindow left:windows)survivingIds.add(left.id);
        int previous=focusHistory.previous(survivingIds);
        focusHistory.forget(w.id);
        final AppWindow returnTo=previous>=0?byId(previous):null;
        IWorkbenchService remote=service;if(remote!=null&&w.display>=0)worker.execute(()->{try{remote.closeLiveWindow(w.display,session);}catch(Exception ignored){}finally{main.post(this::focusCurrent);}});
        AppWindow promoted=primary();arrange(true);
        if(promoted!=null)ensureCardLoading(promoted,true);
        if(returnTo!=null&&!returnTo.removed){
            // Return focus to the app the user actually used before this one.
            select(returnTo);
        }else if(promoted!=null&&promoted.id!=previousPrimary&&railNeedsResume(promoted))resumeRailCard(promoted,this::focusCurrent,null);
        else focusCurrent();
        changed();
    }
    // Fork addition: register/unregister the exit callback alongside the service session.
    private void registerExitCallback(){
        if(exitCallbackRegistered||service==null)return;
        try{service.registerExitCallback(session,exitCallback);exitCallbackRegistered=true;}
        catch(Exception ignored){}
    }
    private void unregisterExitCallback(){
        if(!exitCallbackRegistered||service==null){exitCallbackRegistered=false;return;}
        exitCallbackRegistered=false;
        try{service.unregisterExitCallback(session,exitCallback);}catch(Exception ignored){}
    }
    // Called on the main thread when the service reports the focused app has exited.
    private void handleWindowExited(int displayId){
        android.util.Log.i("WorkbenchScene","WINDOW_EXIT_CALLBACK display="+displayId
                +" ending="+ending+" paused="+paused+" stopped="+stopped);
        if(ending||paused||stopped)return;
        AppWindow exited=null;
        for(AppWindow w:windows)if(w.display==displayId&&!w.removed){exited=w;break;}
        if(exited==null){android.util.Log.i("WorkbenchScene","WINDOW_EXIT_NO_WINDOW display="+displayId);return;}
        // A display can momentarily look empty during rotation/resize. Ignore while the window is
        // still loading, resizing, or a surface reclaim is in flight.
        android.util.Log.i("WorkbenchScene","WINDOW_EXIT_GATE id="+exited.id+" display="+displayId
                +" closing="+exited.closing+" ready="+exited.ready
                +" surfaceBlocked="+stageSurfaceBlocksInput(exited)+" railResume="+railNeedsResume(exited));
        // The helper already confirmed the task is gone. Rotation/resize guards belong there;
        // re-checking them here used to leave a dead card and an empty primary window.
        notice(exited.name+" 已退出");
        remove(exited);
    }
    private AppWindow byId(int id){for(AppWindow w:windows)if(w.id==id)return w;return null;}
    private void pickApp(){pickApp(null);}
    private void pickApp(String targetCardId){
        if(ending)return;if(appPanel!=null&&appPanel.isShowing())return;
        dismissDockInteraction();
        setParallelControlsVisible(false);
        parallelSelection=null;
        appPanel=new AppPanel(this,new AppPanel.Host(){
            public List<AppPanel.Item> selected(){
                List<AppPanel.Item> result=new ArrayList<>();
                for(int i=0;i<slots.size();i++)for(AppWindow w:windows)if(slots.slotOf(w.id)==i)
                    result.add(new AppPanel.Item(w.id,w.component,w.name+(slots.card(w.id).apps.size()>1?" · 组合":""),parallelMode()?w==inputTarget():i==0,w.ready,w.failed,i,slots.size(),w.userId));
                return result;
            }
            public void add(String component){add(component,0);}
            public void add(String component,int userId){addApp(component,userId,targetCardId);}
            public boolean supportsClones(){return true;}
            public void remove(int id){AppWindow w=byId(id);if(w!=null)StageActivity.this.remove(w);}
            public void move(int id,int delta){if(slots.moveSide(id,delta)){arrange(true);changed();}}
            public void select(int id){AppWindow w=byId(id);if(w!=null)selectFromPicker(w,targetCardId);}
        }).forWorkbench(this::recentAppsForPicker);
        if(targetCardId!=null){
            for(AppWindow w:windows)if(slots.card(w.id).id.equals(targetCardId)){appPanel.replacing(cardName(w));break;}
        }
        else if(parallelMode()&&parallelTiles.size()==ParallelSession.MAX_VISIBLE)appPanel.replacingAny();
        AppPanel panel=appPanel;activeDialog=panel;
        syncParallelEdgeGesture();
        panel.setOnDismissListener(d->{if(activeDialog==panel)activeDialog=null;if(appPanel==panel)appPanel=null;recoverAfterDialog();});
        panel.show();backGesture.watchDialog(panel);focusPicker();updateDockHold();
    }
    private void closeParallelCard(String cardId){
        for(AppWindow w:new ArrayList<>(windows))if(slots.card(w.id).id.equals(cardId))remove(w);
    }
    private void focusCurrent(){if(ending||externalPicker||paused||stopped||stageSurfaceResumePending||stageReclaimPending||stageReclaimRunning)return;if(activeDialog!=null&&activeDialog.isShowing())focusPicker();else focusInputTarget();}
    private void recoverAfterDialog(){
        updateDockHold();
        syncParallelEdgeGesture();
        focusCurrent();scheduleLoads();syncRailActivity();
    }
    private void changed(){
        refreshDock();memoryGeneration++;saveState();if(appPanel!=null)appPanel.refresh();renderMemory();
        if(presentation.immersive()||layoutDirty)main.post(this::relayout);
        scheduleMemory(MemorySamplingPolicy.Trigger.CHANGED,false);syncRailActivity();
    }
    private MemorySamplingPolicy memoryPolicy(){
        boolean detail=memoryDialog!=null&&memoryDialog.isShowing();
        // StageMenu displays local ActivityManager.getMemoryInfo() directly; only invoke
        // shell-side dumpsys meminfo subprocesses when Memory Details is open (or local info fails).
        boolean summary=stageMenuDialog!=null&&stageMenuDialog.isShowing()&&systemMemoryKb()[1]<=0;
        memorySampling.update(summary,detail,stopped,ending);return memorySampling;
    }
    private void scheduleMemory(MemorySamplingPolicy.Trigger trigger,boolean changed){
        main.removeCallbacks(memoryTick);long delay=memoryPolicy().delay(trigger,changed);if(delay>=0)main.postDelayed(memoryTick,delay);
    }
    private void sampleMemory(){
        if(!memoryPolicy().active()||sampling||service==null)return;
        if(loads.busy()){scheduleMemory(MemorySamplingPolicy.Trigger.LOAD_BUSY,false);return;}sampling=true;int generation=memoryGeneration;IWorkbenchService remote=service;
        sampler.execute(()->{Bundle result;try{result=remote.liveMemory(session);}catch(Exception error){result=new Bundle();}
            Bundle received=result;main.post(()->{sampling=false;memoryReport=received;renderMemory();
                scheduleMemory(MemorySamplingPolicy.Trigger.COMPLETE,generation!=memoryGeneration);});});
    }
    private static String memorySize(long kb){
        if(kb<0)return "暂不可用";
        return kb>=1024*1024?String.format(java.util.Locale.ROOT,"%.2f GB",kb/1048576d):Math.round(kb/1024d)+" MB";
    }
    private Bundle memoryUsage(){return memoryReport==null?null:memoryReport.getBundle("usage");}
    private long memoryTotal(){Bundle values=memoryUsage();if(values==null)return -1;long sum=0;boolean any=false;
        List<String> keys=new ArrayList<>();keys.add(MemorySampler.HOST);keys.add(MemorySampler.HELPER);
        for(AppWindow w:windows)keys.add(ComponentName.unflattenFromString(w.component).getPackageName());
        for(String key:keys){long value=values.getLong(key,-1);if(value>=0){sum+=value;any=true;}}
        return any?sum:-1;
    }
    private boolean memoryComplete(){Bundle values=memoryUsage();if(values==null)return false;
        if(values.getLong(MemorySampler.HOST,-1)<0||values.getLong(MemorySampler.HELPER,-1)<0)return false;
        for(AppWindow w:windows)if(values.getLong(ComponentName.unflattenFromString(w.component).getPackageName(),-1)<0)return false;
        return memoryReport.getBoolean("complete");
    }
    private long[] systemMemoryKb(){
        android.app.ActivityManager am=getSystemService(android.app.ActivityManager.class);
        if(am!=null){
            android.app.ActivityManager.MemoryInfo info=new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(info);
            if(info.totalMem>0)return new long[]{Math.max(0,info.availMem/1024),info.totalMem/1024};
        }
        if(memoryReport!=null)return new long[]{memoryReport.getLong("availableKb",-1),memoryReport.getLong("deviceKb",-1)};
        return new long[]{-1,-1};
    }
    private void renderMemory(){
        boolean menuVisible=stageMenuDialog instanceof WorkbenchDialog&&stageMenuDialog.isShowing();
        boolean detailActive=memoryPolicy().active();
        if(!menuVisible&&!detailActive)return;
        long[] systemMemory=systemMemoryKb();
        if(menuVisible)
            StageMenu.updateMemorySummary((WorkbenchDialog)stageMenuDialog,StageMenuPresentation.memorySummary(systemMemory[0],systemMemory[1],memoryReport!=null));
        if(!detailActive)return;
        long total=memoryTotal();
        if(memoryRows!=null){
            memoryRows.removeAllViews();
            addMemoryRow("系统可用 / 总内存",systemMemory[0]>=0&&systemMemory[1]>0?memorySize(systemMemory[0])+" / "+memorySize(systemMemory[1]):"暂不可用");
            addMemoryRow("工作台与已加入应用",total<0?"暂不可用":"约 "+memorySize(total));
            Bundle usage=memoryUsage();addMemoryRow("纸飞工作台",usage==null?"暂不可用":memorySize(usage.getLong(MemorySampler.HOST,-1)));
            addMemoryRow("内置服务",usage==null?"暂不可用":memorySize(usage.getLong(MemorySampler.HELPER,-1)));
            for(int i=0;i<slots.size();i++)for(AppWindow w:windows)if(slots.slotOf(w.id)==i)addMemoryRow(w.name+(i==0?" · 主窗":""),usage==null?"暂不可用":memorySize(usage.getLong(ComponentName.unflattenFromString(w.component).getPackageName(),-1)));
        }
        if(BuildConfig.DEBUG&&memoryReport!=null){
            org.json.JSONObject report=new org.json.JSONObject();try{report.put("totalKb",total).put("availableKb",systemMemory[0]).put("deviceKb",systemMemory[1]).put("complete",memoryComplete()).put("durationMs",memoryReport.getLong("durationMs")).put("cached",memoryReport.getBoolean("cached"));Bundle usage=memoryUsage();if(usage!=null)for(String key:usage.keySet())report.put(key,usage.getLong(key));}catch(Exception ignored){}
            getSharedPreferences("workspace",MODE_PRIVATE).edit().putString("memory_report",report.toString()).apply();
        }
    }
    private void addMemoryRow(String name,String value){addMetricRow(memoryRows,name,value,WorkbenchUi.ACCENT);}
    private void addMetricRow(LinearLayout container,String name,String value,int valueColor){
        if(container==null)return;
        LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);row.setPadding(dp(12),dp(14),dp(12),dp(14));
        TextView label=WorkbenchUi.text(this,name,14,WorkbenchUi.INK);label.setSingleLine();label.setEllipsize(android.text.TextUtils.TruncateAt.END);row.addView(label,new LinearLayout.LayoutParams(0,-2,1));
        TextView amount=WorkbenchUi.text(this,value,14,valueColor);amount.setFontFeatureSettings("tnum");amount.setPadding(dp(12),0,0,0);row.addView(amount);container.addView(row);
    }
    private boolean powerMonitoringActive(){
        boolean menuShowing=stageMenuDialog!=null&&stageMenuDialog.isShowing();
        boolean detailShowing=memoryDialog!=null&&memoryDialog.isShowing();
        return PowerMonitorPolicy.active(menuShowing,detailShowing,powerOverlayEnabled,paused,stopped,ending);
    }
    private void schedulePower(boolean immediate){
        main.removeCallbacks(powerTick);
        long delay=PowerMonitorPolicy.nextDelayMs(powerMonitoringActive(),immediate);
        if(delay>=0)main.postDelayed(powerTick,delay);
    }
    private void samplePower(){
        if(!powerMonitoringActive()||powerSampling||sampler.isShutdown())return;
        powerSampling=true;
        sampler.execute(()->{
            PowerMonitorPolicy.RawSample raw=PowerSampler.sample(StageActivity.this);
            main.post(()->{
                powerSampling=false;
                if(ending)return;
                powerMonitor.record(raw);
                renderPower();
                schedulePower(false);
            });
        });
    }
    private void renderPower(){
        PowerMonitorPolicy.Snapshot snap=powerMonitor.latest();
        if(powerOverlay!=null&&powerOverlayEnabled)powerOverlay.render(snap);
        if(stageMenuDialog instanceof WorkbenchDialog&&stageMenuDialog.isShowing()){
            StageMenu.updatePowerSummary((WorkbenchDialog)stageMenuDialog,
                    PowerMonitorPolicy.compactSummary(snap),PowerOverlayView.textColorFor(snap));
        }
        if(powerRows!=null){
            powerRows.removeAllViews();
            addMetricRow(powerRows,"实时整机功耗",PowerMonitorPolicy.detailPowerValue(snap),
                    snap.powerState==PowerMonitorPolicy.PowerState.CHARGING?PowerOverlayView.COLOR_CHARGING:WorkbenchUi.ACCENT);
            addMetricRow(powerRows,"电池温度",PowerMonitorPolicy.detailTemperatureValue(snap),
                    PowerOverlayView.textColorFor(snap));
            if(snap.hasCurrentAndVoltage()){
                addMetricRow(powerRows,"电流 / 电压",PowerMonitorPolicy.detailElectricalValue(snap),WorkbenchUi.MUTED);
            }
        }
    }
    private void setPowerOverlayEnabled(boolean enabled,boolean announce){
        if(powerOverlayEnabled==enabled)return;
        powerOverlayEnabled=enabled;
        syncPowerOverlay();
        saveMenuPreferences();
        schedulePower(true);
        if(announce)notice(enabled?"已开启功耗浮标（可拖动）":"已关闭功耗浮标");
    }
    private void syncPowerOverlay(){
        if(powerOverlay==null)return;
        boolean visible=powerOverlayEnabled&&!ending;
        powerOverlay.setVisibility(visible?View.VISIBLE:View.GONE);
        if(visible){
            positionPowerOverlay();
            powerOverlay.render(powerMonitor.latest());
        }
    }
    private void positionPowerOverlay(){
        if(powerOverlay==null||scene==null||scene.getWidth()==0||scene.getHeight()==0)return;
        float top=dp(6);
        if(presentation.immersive()){
            WindowInsets insets=scene.getRootWindowInsets();
            if(insets!=null){
                int cutoutTop=insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout()).top;
                if(cutoutTop>0)top=Math.max(top,cutoutTop+dp(4));
            }
        }
        powerOverlay.setSafeBounds(dp(8),top,scene.getWidth()-dp(8),scene.getHeight()-dp(8));
    }
    private void showMemory(){
        if(ending)return;WorkbenchDialog dialog=new WorkbenchDialog(this,"内存与功耗","功耗每 2 秒 · 内存每 15 秒更新",480);
        powerRows=WorkbenchUi.column(dialog.getContext());dialog.body.addView(powerRows);
        android.widget.Switch overlaySwitch=WorkbenchUi.toggle(dialog.getContext(),dialog.body,"常驻功耗浮标","在工作台角落悬浮显示功耗与温度，支持拖动",powerOverlayEnabled);
        overlaySwitch.setOnCheckedChangeListener((buttonView,isChecked)->setPowerOverlayEnabled(isChecked,false));
        dialog.divider();
        memoryRows=WorkbenchUi.column(dialog.getContext());dialog.body.addView(memoryRows);dialog.divider();
        TextView note=WorkbenchUi.text(dialog.getContext(),"功耗为整机电池端估算（含屏幕与系统），受机型电流精度及充放电状态影响；按需低频采样，关闭后不占后台。内存按进程 PSS 估计，包含应用原有内存。",12,WorkbenchUi.MUTED);note.setPadding(dp(12),0,dp(12),dp(8));dialog.body.addView(note);
        dialog.action("完成",false,dialog::dismiss);memoryDialog=dialog;showWorkbenchDialog(dialog);renderMemory();renderPower();scheduleMemory(MemorySamplingPolicy.Trigger.OPEN,false);schedulePower(true);
    }
    private void leave(){if(ending)return;ending=true;syncTouchLayer();release();finish();}
    private void returnHome(){
        if(ending)return;
        startActivity(new Intent(this,MainActivity.class).putExtra(MainActivity.EXTRA_SHOW_HOME,true)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP));
        leave();
    }
    private void syncKeepScreenOn(){
        boolean keepOn=keepScreenOnEnabled&&!paused&&!stopped&&!ending;
        if(keepScreenOnApplied==keepOn)return;
        keepScreenOnApplied=keepOn;
        android.view.Window window=getWindow();
        if(window==null)return;
        if(keepOn)window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    private void release(){
        syncKeepScreenOn();
        dismissDockInteraction();
        unregisterScreenOffUnlockReceiver();
        screenOffPaused=false;screenOffPausedDisplays=null;
        main.removeCallbacks(relaxRefreshRate);
        main.removeCallbacks(portraitTick);main.removeCallbacks(checkInputStatusTask);portraitHint.hide();
        railActivity.invalidate();keyboard.release(service,session);stopAnimation();main.removeCallbacks(armRailDrag);loads.clear(android.os.SystemClock.uptimeMillis());main.removeCallbacks(loadTick);main.removeCallbacks(memoryTick);main.removeCallbacks(powerTick);saveState();if(persistence!=null)persistence.flushCurrent();
        if(activeDialog!=null&&activeDialog.isShowing())activeDialog.dismiss();
        for(AppWindow w:windows)w.cancelTouch();IWorkbenchService remote=service;
        if(remote!=null&&!worker.isShutdown())worker.execute(()->{try{remote.closeLiveStage(session);}catch(Exception ignored){}});
    }
    private void syncAllTextureOpacity(){
        for(AppWindow w:windows)w.syncTextureOpacity();
    }
    @Override protected void onUserLeaveHint(){
        super.onUserLeaveHint();
        boolean parkSurfaces=StagePresentation.parkBackgroundSurfaces(android.os.Build.MANUFACTURER,
                android.os.Build.DEVICE,android.os.Build.VERSION.SDK_INT);
        if(StagePresentation.shouldPrepareBackgroundHandoff(ending,started,isChangingConfigurations(),
                externalPicker,stageBackgroundPrepared,parkSurfaces)&&service!=null){
            stageBackgroundPrepared=true;
            syncAllTextureOpacity();
            snapshotStageTasks();
        }
    }
    @Override protected void onPause(){unregisterDefaultImeObserver();if(rotationController!=null)rotationController.onPause();focusGate.invalidate();if(splitDivider!=null)splitDivider.cancel();cancelParallelResize();keyboard.release(service,session);paused=true;refreshRatePolicy.reset();syncHostRefreshRate(false);syncKeepScreenOn();syncTouchLayer();main.removeCallbacks(portraitTick);main.removeCallbacks(powerTick);portraitHint.hide();dismissDockInteraction();parallelEdgeGesture.cancel();parallelEdgeGesture.updateExclusion(false);setParallelControlsVisible(false);updateDockHold();super.onPause();}
    private void handlePendingAppLockResume(String unlockedId){
        if(ending||paused||stopped)return;
        if(unlockedId!=null&&!unlockedId.isEmpty()){
            pendingAppLockWindowId=null;
            for(AppWindow w:windows){
                if(unlockedId.equals(w.windowId)&&!w.removed&&!w.closing){
                    if(w.failed||w.display<0)retryWindow(w);
                    break;
                }
            }
            return;
        }
        if(pendingAppLockWindowId!=null){
            String pendingId=pendingAppLockWindowId;
            pendingAppLockWindowId=null;
            for(AppWindow w:windows){
                if(pendingId.equals(w.windowId)&&!w.removed&&w.failed&&w.display<0){
                    w.launchAuthorized=false;pendingSelection=RailLazyLoadPolicy.clearPendingSelection(pendingSelection,w.id);
                    w.cover.showStatus("需要解锁后才能打开 · 点按重试");
                    break;
                }
            }
            syncRailActivity();
        }
    }
    @Override protected void onResume(){
        super.onResume();paused=false;stopped=false;stageBackgroundPrepared=false;
        registerDefaultImeObserver();
        unregisterScreenOffUnlockReceiver();
        refreshRatePolicy.onInteraction(SystemClock.uptimeMillis());
        syncHostRefreshRate(false);
        if(rotationController!=null)rotationController.onResume();
        if(stageSurfacesParked&&service!=null){
            syncAllTextureOpacity();
            restoreStageSurfaces(null,0);
        }else if((stageReclaimPending||pendingAppLockWindowId!=null)&&service!=null){
            syncAllTextureOpacity();
            resumeFromScreenOffIfNeeded();
            reconcileStageTasks(null,0);
        }else{
            resumeStageUi(false);
            resumeFromScreenOffIfNeeded();
            syncAllTextureOpacity();
        }
        flushPendingPackageChanges();
        refreshDefaultInputMethod(true);
    }
    private boolean isDeviceInteractive(){
        android.os.PowerManager pm=getSystemService(android.os.PowerManager.class);
        if(pm==null)return true;
        try{return pm.isInteractive();}catch(RuntimeException ignored){return true;}
    }
    private void pauseStageForScreenOff(){
        if(screenOffPaused||service==null)return;
        List<Integer> activeDisplays=new ArrayList<>();
        for(AppWindow w:windows){
            if(w.display>0&&!w.removed&&!w.closing&&!railActivity.inactive(w.display))activeDisplays.add(w.display);
        }
        screenOffPaused=true;
        registerScreenOffUnlockReceiver();
        if(activeDisplays.isEmpty()){
            screenOffPausedDisplays=new int[0];
            return;
        }
        int[] displays=new int[activeDisplays.size()];
        for(int i=0;i<displays.length;i++)displays[i]=activeDisplays.get(i);
        screenOffPausedDisplays=displays;
        IWorkbenchService remote=service;
        worker.execute(()->{
            try{remote.setLiveWindowsActive(displays,false,session);}
            catch(Exception error){android.util.Log.w("WorkbenchScene","Screen-off pause failed",error);}
        });
    }
    private void resumeFromScreenOffIfNeeded(){
        if(!screenOffPaused)return;
        int[] displays=screenOffPausedDisplays;
        screenOffPaused=false;
        screenOffPausedDisplays=null;
        if(displays==null||displays.length==0||service==null)return;
        IWorkbenchService remote=service;
        worker.execute(()->{
            try{remote.setLiveWindowsActive(displays,true,session);}
            catch(Exception error){android.util.Log.w("WorkbenchScene","Screen-on resume failed",error);}
            main.post(()->{if(!ending&&!paused&&!stopped){focusCurrent();syncRailActivity();}});
        });
    }
    private void registerScreenOffUnlockReceiver(){
        if(screenOffUnlockReceiver!=null)return;
        android.content.BroadcastReceiver receiver=new android.content.BroadcastReceiver(){
            @Override public void onReceive(android.content.Context context,Intent intent){
                if(!Intent.ACTION_USER_PRESENT.equals(intent==null?null:intent.getAction()))return;
                unregisterScreenOffUnlockReceiver();
                if(stopped&&screenOffPaused&&!ending){
                    // Wait briefly so unlocking directly back into StageActivity cancels the handoff.
                    main.removeCallbacks(deferredScreenOffHandoff);
                    main.postDelayed(deferredScreenOffHandoff,350L);
                }
            }
        };
        screenOffUnlockReceiver=receiver;
        android.content.IntentFilter filter=new android.content.IntentFilter(Intent.ACTION_USER_PRESENT);
        try{
            if(android.os.Build.VERSION.SDK_INT>=33)registerReceiver(receiver,filter,android.content.Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(receiver,filter);
        }catch(RuntimeException ignored){
            screenOffUnlockReceiver=null;
        }
    }
    private void unregisterScreenOffUnlockReceiver(){
        main.removeCallbacks(deferredScreenOffHandoff);
        android.content.BroadcastReceiver receiver=screenOffUnlockReceiver;
        if(receiver==null)return;
        screenOffUnlockReceiver=null;
        try{unregisterReceiver(receiver);}catch(RuntimeException ignored){}
    }
    private void resumeStageUi(boolean deferFocusAndRail){
        if(paused||ending)return;
        activityProbe.markActive(SystemClock.uptimeMillis());
        main.removeCallbacks(portraitTick);
        main.postDelayed(portraitTick,PORTRAIT_PROBE_INTERVAL_MS);
        updateDockHold();if(!imagePicking)externalPicker=false;
        parallelEdgeGesture.updateExclusion(parallelEdgeAvailable());
        syncKeepScreenOn();
        syncPowerOverlay();
        schedulePower(true);
        syncTouchLayer();
        if(started){
            if(!animating){liveReflow=false;arrange(false);}
            if(!deferFocusAndRail)main.post(this::focusCurrent);
            scheduleLoads();scheduleMemory(MemorySamplingPolicy.Trigger.OPEN,false);
            loadDockRecents();
            if(!deferFocusAndRail)syncRailActivity();
        }
    }
    private int[] openStageDisplays(){
        int count=0;
        for(AppWindow window:windows)if(window.display>0)count++;
        int[] displays=new int[count];
        int index=0;
        for(AppWindow window:windows)if(window.display>0)displays[index++]=window.display;
        return displays;
    }
    private boolean stageSurfaceBlocksInput(AppWindow window){
        return stageSurfaceResumePending||stageReclaimPending||stageReclaimRunning||stageSurfaceFailures.contains(window.display);
    }
    private void retryStageWindow(AppWindow target){
        if(stageSurfaceResumePending||stageReclaimRunning)return;
        if(StagePresentation.parkBackgroundSurfaces(android.os.Build.MANUFACTURER,
                android.os.Build.DEVICE,android.os.Build.VERSION.SDK_INT))restoreStageSurfaces(target,0);
        else reconcileStageTasks(target,0);
    }
    private void finishStageRetryTarget(AppWindow retryTarget){
        if(retryTarget==null||retryTarget.removed||retryTarget.closing)return;
        if(stageSurfaceFailures.contains(retryTarget.display)){
            stageSurfaceFailures.remove(retryTarget.display);
            railActivity.forget(retryTarget.display);
            retryTarget.activityPaused=false;retryTarget.pauseEscapeGuard.onResumedOrReset();
            retryTarget.clearRailFrame();
            retryTarget.failed=true;retryTarget.ready=false;
            if(!parallelMode()&&!slots.primaryCard(retryTarget.id))select(retryTarget);
            else retryWindow(retryTarget);
        }else if(!parallelMode()&&!slots.primaryCard(retryTarget.id))select(retryTarget);
        else focusCurrent();
    }
    private void parkStageSurfaces(){
        stageReclaimPending=false;stageReclaimRunning=false;
        deferredStageSelection=null;deferredStageSelectionAfter=null;
        if(!StagePresentation.reclaimTasksAfterStop(ending,started,isChangingConfigurations())||service==null
                ||!StagePresentation.parkBackgroundSurfaces(android.os.Build.MANUFACTURER,
                        android.os.Build.DEVICE,android.os.Build.VERSION.SDK_INT))return;
        stageSurfacesParked=true;
        ++stageSurfaceGeneration;
        syncAllTextureOpacity();
        IWorkbenchService remote=service;
        worker.execute(()->{
            try{
                Bundle result=remote.setLiveStagePresented(false,session);
                if(!result.getBoolean("success"))android.util.Log.w("WorkbenchScene","Unable to park workspace surfaces");
            }catch(Exception error){android.util.Log.w("WorkbenchScene","Workspace surface park failed",error);}
        });
    }
    private void snapshotStageTasks(){
        stageReclaimRunning=false;
        if(!StagePresentation.reclaimTasksAfterStop(ending,started,isChangingConfigurations())||service==null)return;
        stageReclaimPending=true;
        ++stageSurfaceGeneration;
        syncAllTextureOpacity();
        IWorkbenchService remote=service;
        worker.execute(()->{
            try{remote.reconcileLiveStage(true,session);}
            catch(Exception|LinkageError error){android.util.Log.w("WorkbenchScene","Workspace task snapshot failed",error);}
        });
    }
    private void restoreStageSurfaces(AppWindow retryTarget,int attempt){
        if(ending||stopped||service==null)return;
        stageSurfacesParked=false;stageSurfaceResumePending=true;
        int generation=++stageSurfaceGeneration;
        syncAllTextureOpacity();
        IWorkbenchService remote=service;
        worker.execute(()->{
            Bundle result;
            try{result=remote.setLiveStagePresented(true,session);}
            catch(Exception error){android.util.Log.w("WorkbenchScene","Workspace surface resume failed",error);result=new Bundle();}
            Bundle reply=result==null?Bundle.EMPTY:result;
            main.post(()->{
                if(ending||stopped||generation!=stageSurfaceGeneration||remote!=service)return;
                StageReclaimPolicy.Decision decision=StageReclaimPolicy.decide(
                        reply.getBoolean("success"),reply.getBoolean("hostPending"),attempt,
                        reply.getIntArray("failedDisplays"),openStageDisplays());
                if(decision.retry){
                    main.postDelayed(()->{
                        if(!ending&&!stopped&&generation==stageSurfaceGeneration)restoreStageSurfaces(retryTarget,attempt+1);
                    },decision.retryDelayMs);
                    return;
                }
                stageSurfaceResumePending=false;
                stageSurfacesParked=decision.keepPending;
                stageSurfaceFailures.clear();
                for(int display:decision.failureDisplays)stageSurfaceFailures.add(display);
                if(StageReenterPolicy.reconcileMarksAllFailed(
                        reply.getBoolean("success"),stageSurfaceFailures.size(),reply.getBoolean("hostPending"))){
                    for(AppWindow window:windows)if(window.display>0)stageSurfaceFailures.add(window.display);
                }
                java.util.Map<Integer,Long> reclaimedAfter=new java.util.HashMap<>();
                int[] reclaimed=reply.getIntArray("reclaimedDisplays");
                long[] perDisplayAfter=reply.getLongArray("reclaimedFrameAfterNanos");
                long fallbackAfter=reply.getLong("frameAfterNanos",0L);
                if(reclaimed!=null){
                    for(int i=0;i<reclaimed.length;i++){
                        long after=(perDisplayAfter!=null&&i<perDisplayAfter.length&&perDisplayAfter[i]>0L)
                                ?perDisplayAfter[i]:fallbackAfter;
                        reclaimedAfter.put(reclaimed[i],after);
                    }
                }
                for(AppWindow window:windows){
                    if(stageSurfaceFailures.contains(window.display)){window.cover.showStatus("画面未接续 · 点按重试");window.syncTextureOpacity();}
                    else{
                        Long after=reclaimedAfter.get(window.display);
                        window.markPostReclaimPending(after!=null?after:fallbackAfter);
                        window.showFrame();
                    }
                }
                resumeStageUi(false);
                AppWindow deferred=deferredStageSelection;Runnable deferredAfter=deferredStageSelectionAfter;
                deferredStageSelection=null;deferredStageSelectionAfter=null;
                if(deferred!=null&&!deferred.removed&&!deferred.closing)select(deferred,deferredAfter);
                finishStageRetryTarget(retryTarget);
                syncAllTextureOpacity();
            });
        });
    }
    private void reconcileStageTasks(AppWindow retryTarget,int attempt){
        if(ending||stopped||service==null)return;
        stageReclaimPending=false;stageReclaimRunning=true;
        int generation=++stageSurfaceGeneration;
        syncAllTextureOpacity();
        IWorkbenchService remote=service;
        worker.execute(()->{
            Bundle result;
            try{result=remote.reconcileLiveStage(false,session);}
            catch(Exception|LinkageError error){android.util.Log.w("WorkbenchScene","Workspace task reconcile failed",error);result=new Bundle();}
            Bundle reply=result==null?Bundle.EMPTY:result;
            main.post(()->{
                if(ending||stopped||generation!=stageSurfaceGeneration||remote!=service)return;
                stageReclaimRunning=false;
                StageReclaimPolicy.Decision decision=StageReclaimPolicy.decide(
                        reply.getBoolean("success"),reply.getBoolean("hostPending"),attempt,
                        reply.getIntArray("failedDisplays"),openStageDisplays());
                stageReclaimPending=decision.keepPending;
                if(decision.retry){
                    main.postDelayed(()->{
                        if(!ending&&!stopped&&generation==stageSurfaceGeneration)reconcileStageTasks(retryTarget,attempt+1);
                    },decision.retryDelayMs);
                    return;
                }
                stageSurfaceFailures.clear();
                for(int display:decision.failureDisplays)stageSurfaceFailures.add(display);
                if(StageReenterPolicy.reconcileMarksAllFailed(
                        reply.getBoolean("success"),stageSurfaceFailures.size(),reply.getBoolean("hostPending"))){
                    for(AppWindow window:windows)if(window.display>0)stageSurfaceFailures.add(window.display);
                }
                java.util.Map<Integer,Long> reclaimedAfter=new java.util.HashMap<>();
                int[] reclaimed=reply.getIntArray("reclaimedDisplays");
                long[] perDisplayAfter=reply.getLongArray("reclaimedFrameAfterNanos");
                long fallbackAfter=reply.getLong("frameAfterNanos",0L);
                if(reclaimed!=null){
                    for(int i=0;i<reclaimed.length;i++){
                        long after=(perDisplayAfter!=null&&i<perDisplayAfter.length&&perDisplayAfter[i]>0L)
                                ?perDisplayAfter[i]:fallbackAfter;
                        reclaimedAfter.put(reclaimed[i],after);
                    }
                }
                for(AppWindow window:windows){
                    if(stageSurfaceFailures.contains(window.display)){
                        window.cover.showStatus("画面未接续 · 点按重试");
                        window.syncTextureOpacity();
                    }else{
                        Long after=reclaimedAfter.get(window.display);
                        if(after!=null)window.markPostReclaimPending(after);
                        window.showFrame();
                    }
                }
                resumeStageUi(false);
                AppWindow deferred=deferredStageSelection;Runnable deferredAfter=deferredStageSelectionAfter;
                deferredStageSelection=null;deferredStageSelectionAfter=null;
                if(deferred!=null&&!deferred.removed&&!deferred.closing)select(deferred,deferredAfter);
                finishStageRetryTarget(retryTarget);
                handlePendingAppLockResume(reply.getString("appLockUnlockedWindowId"));
                syncAllTextureOpacity();
            });
        });
    }
    @Override public void onTrimMemory(int level){super.onTrimMemory(level);if(stopped&&level>=TRIM_MEMORY_COMPLETE&&!ending)leave();}
    @Override protected void onStop(){
        super.onStop();stopped=true;syncKeepScreenOn();syncTouchLayer();main.removeCallbacks(memoryTick);main.removeCallbacks(powerTick);
        if(rotationController!=null)rotationController.onStop(isChangingConfigurations());
        if(!ending&&!externalPicker&&!isChangingConfigurations()){
            trackingRail=false;touchedSide=null;railDismissHapticTriggered=false;railDragArmed=false;railDragDirect=false;main.removeCallbacks(armRailDrag);
            for(AppWindow w:new ArrayList<>(windows)){w.cancelTouch();w.sweep.snap(0);w.sweepY.snap(0);w.railDragging=false;if(w.closing)remove(w);}arrange(false);stopAnimation();liveReflow=false;
            main.removeCallbacks(loadTick);saveState();
        }
        if(persistence!=null)persistence.flushCurrent();
        boolean parkSurfaces=StagePresentation.parkBackgroundSurfaces(android.os.Build.MANUFACTURER,
                android.os.Build.DEVICE,android.os.Build.VERSION.SDK_INT);
        boolean interactive=isDeviceInteractive();
        if(parkSurfaces)parkStageSurfaces();
        else if(StagePresentation.shouldPauseForScreenOff(ending,started,isChangingConfigurations(),
                externalPicker,stageBackgroundPrepared,false,interactive))pauseStageForScreenOff();
        else if(StagePresentation.shouldSnapshotOnStop(ending,started,isChangingConfigurations(),
                externalPicker,stageBackgroundPrepared,false,interactive))snapshotStageTasks();
    }
    @Override protected void onDestroy(){main.removeCallbacks(relaxRefreshRate);main.removeCallbacks(flushPendingImeCompat);unregisterDefaultImeObserver();unregisterScreenOffUnlockReceiver();if(rotationController!=null)rotationController.onDestroy();unregisterExitCallback();if(touchLayer!=null)touchLayer.close();if(imeLayer!=null)imeLayer.close();if(backGesture!=null)backGesture.close();if(active.get()==this)active.clear();BridgeState.remove(bridgeListener);if(!ending)release();ending=true;worker.shutdown();sampler.shutdown();icons.shutdownNow();background.close();dockRecents.close();dockVisibility.close();if(dockCatalog!=null)dockCatalog.close();if(packageEvents!=null)packageEvents.close();super.onDestroy();}
    @Override public void onConfigurationChanged(Configuration config){
        liveReflow=false;dismissDockInteraction();
        for(AppWindow w:windows)w.cancelTouch();
        fullscreenContentCard=null;
        if(fullscreenMotion.active()){
            scene.getViewTreeObserver().removeOnPreDrawListener(fullscreenLayout);
            fullscreenMotion.cancelLayout();
            renderFullscreenChrome();
        }
        if(splitDivider!=null)splitDivider.cancel();
        cancelParallelResize();
        parallelEdgeGesture.cancel();
        super.onConfigurationChanged(config);if(rotationController!=null)rotationController.onConfigurationChanged();if(backGesture!=null)backGesture.cancel();configureFullscreenWindow();layoutDirty=true;scene.requestLayout();
    }
    private boolean stageChromeReady(){
        return StageReenterPolicy.isChromeReady(draft!=null,started,backdropHost!=null&&backdropHost.isSceneReady());
    }
    private void relayout(){relayout(liveReflow);}
    private void relayout(boolean animate){
        portraitHint.hide();
        if(ending||fullscreenMotion.waitingForLayout()||scene.getWidth()==0||scene.getHeight()==0)return;
        if(!stageChromeReady())return;
        if(parallelMode())syncParallelTiles();
        updateStageControls();
        int sceneW=scene.getWidth(),sceneH=scene.getHeight();
        boolean workspaceFullscreen=presentation.workspaceFullscreen();
        if(started&&(workspaceFullscreen||parallelMode())&&(sceneW!=lastSceneWidth||sceneH!=lastSceneHeight)){
            layoutDirty=true;
        }
        lastSceneWidth=sceneW;lastSceneHeight=sceneH;
        android.graphics.Rect bounds=getWindowManager().getCurrentWindowMetrics().getBounds();
        CanvasSize size=CanvasSize.from(bounds.width(),bounds.height(),getResources().getDisplayMetrics().densityDpi);
        if(size.width!=logicalWidth||size.height!=logicalHeight||size.density!=density||layoutDirty){
            layoutDirty=false;presentation.clearPrimaryCanvasRequest();resizeCanvas(size,animate,workspaceFullscreen,false);
        }
        arrange(animate);
        saveState();
        refreshDock();if(appPanel!=null&&appPanel.isShowing())appPanel.configurationChanged();
        if(activeDialog instanceof WorkbenchDialog)((WorkbenchDialog)activeDialog).fit();syncRailActivity();
    }
    private void positionTopRailHandle(){
        if(topRailHandle==null||scene==null||scene.getWidth()==0)return;
        FrameLayout.LayoutParams lp=(FrameLayout.LayoutParams)topRailHandle.getLayoutParams();
        topRailHandle.setTranslationX((scene.getWidth()-lp.width)/2f);
        if(railHidden()){
            float topY=0f;
            if(presentation.immersive()){
                WindowInsets insets=scene.getRootWindowInsets();
                if(insets!=null)topY=insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout()).top;
            }
            topRailHandle.setTranslationY(topY);
            return;
        }
        float centerY=presentedRailBottom()+dp(StageLayout.TOP_RAIL_HANDLE_GAP_DP)+dp(10);
        topRailHandle.setTranslationY(centerY-lp.height/2f);
    }
    private void updateStageControls(){
        if(!stageChromeReady()){
            toolbar.setVisibility(View.INVISIBLE);
            toolbar.setChromeInteractive(false);
            restoreButton.setVisibility(View.GONE);
            setChromeButtonInteractive(restoreButton,false);
            if(topRailHandle!=null){
                topRailHandle.setVisibility(View.GONE);
                setChromeButtonInteractive(topRailHandle,false);
            }
            parallelTools.setVisibility(View.GONE);
            return;
        }
        boolean parallel=parallelMode(),controlsVisible=presentation.parallelControlsVisible();
        boolean topHandleMode=topHandleMenu();
        boolean cornerMenu=!parallel&&!topHandleMode&&presentation.immersive();
        toolbar.setVisibility(parallel||topHandleMode||presentation.immersive()?View.GONE:View.VISIBLE);
        toolbar.setChromeInteractive(!parallel&&!topHandleMode&&!presentation.immersive());
        restoreButton.setVisibility(cornerMenu?View.VISIBLE:View.GONE);
        setChromeButtonInteractive(restoreButton,cornerMenu);
        if(topRailHandle!=null){
            topRailHandle.setVisibility(topHandleMode?View.VISIBLE:View.GONE);
            setChromeButtonInteractive(topRailHandle,topHandleMode);
            if(topHandleMode)positionTopRailHandle();
        }
        previewParallelEdge(parallelEdgeProgress);
        syncParallelEdgeGesture();
        parallelTools.setSelected(controlsVisible);
        WindowInsets insets=scene.getRootWindowInsets();
        if(insets!=null)positionRestore(insets);
        positionPowerOverlay();
        if(parallel||cornerMenu||topHandleMode)return;
        FrameLayout.LayoutParams bar=(FrameLayout.LayoutParams)toolbar.getLayoutParams();
        int barWidth=Math.round(railWidth());
        if(bar.width!=barWidth){bar.width=barWidth;toolbar.setLayoutParams(bar);toolbar.fit(barWidth);}
        toolbar.setTranslationX(style.railRight?scene.getWidth()-barWidth:0);
    }
    private boolean cardHasStaleCanvas(int windowId){
        WorkspaceCard card=slots.card(windowId);
        if(card==null)return false;
        for(AppWindow w:windows){
            WorkspaceCard other=slots.card(w.id);
            if(other!=null&&card.id.equals(other.id)&&w.canvasStale)return true;
        }
        return false;
    }
    private boolean cardHasOrientationMismatch(int windowId){
        WorkspaceCard card=slots.card(windowId);
        if(card==null||logicalWidth<=0||logicalHeight<=0)return false;
        boolean stageLandscape=logicalWidth>logicalHeight;
        for(AppWindow w:windows){
            WorkspaceCard other=slots.card(w.id);
            if(other!=null&&card.id.equals(other.id)&&!w.portraitCanvas
                    &&w.canvasWidth>0&&w.canvasHeight>0
                    &&(w.canvasWidth>w.canvasHeight)!=stageLandscape)return true;
        }
        return false;
    }
    private void adaptFullscreenPrimary(){
        if(parallelMode()||ending||paused||stopped||resizing||animating||layoutDirty||trackingRail)return;
        for(AppWindow w:windows)if(w.touching&&slots.primaryCard(w.id))return;
        if(!presentation.takePrimaryCanvasRequest())return;
        resizeCanvas(CanvasSize.nativeDisplay(logicalWidth,logicalHeight,density),true,presentation.workspaceFullscreen(),true);
    }
    private void resizeCanvas(CanvasSize size,boolean animate,boolean fullscreenCanvas,boolean primaryOnly){
        resizeCanvas(size,animate,fullscreenCanvas,primaryOnly,null);
    }
    private void resizeCanvas(CanvasSize size,boolean animate,boolean fullscreenCanvas,boolean primaryOnly,
                              List<AppWindow> selectedWindows){
        boolean liveSplit=splitPreview!=null,keepLive=liveSplit||liveReflow||animate||parallelMode();
        boolean wholeScene=!primaryOnly&&selectedWindows==null;
        boolean fullscreenToggle=applyingFullscreenLayout;
        boolean alignFullscreenCanvas=primaryOnly||fullscreenToggle||selectedWindows!=null;
        boolean parallelTransition=parallelLayoutChanged;
        if(wholeScene){
            parallelLayoutChanged=false;
            for(AppWindow w:new ArrayList<>(windows))if(w.closing)remove(w);
        }
        int oldWidth=logicalWidth,oldHeight=logicalHeight,oldDensity=density;
        logicalWidth=size.width;logicalHeight=size.height;density=size.density;
        if(wholeScene){trackingRail=false;touchedSide=null;if(!liveReflow&&!animate)stopAnimation();}
        boolean deferSideWindows=!parallelMode()&&wholeScene;
        int deferredSideCount=0;
        List<AppWindow> changedWindows=new ArrayList<>();
        for(AppWindow w:windows){
            if(primaryOnly&&(!slots.primaryCard(w.id)||w.closing))continue;
            if(selectedWindows!=null&&!selectedWindows.contains(w))continue;
            if(!animate||!w.railDragging){w.sweep.snap(0);w.sweepY.snap(0);w.railDragging=false;}
            if(deferSideWindows&&w.display>=0&&!slots.primaryCard(w.id)&&!w.closing){
                w.canvasStale=true;
                deferredSideCount++;
                continue;
            }
            w.canvasStale=false;
            if(resizeSurface(w,liveReflow,fullscreenCanvas,alignFullscreenCanvas)){
                w.cancelTouch();
                changedWindows.add(w);
            }
        }
        if(deferredSideCount>0&&!changedWindows.isEmpty()){
            android.util.Log.i("WorkbenchScene","RESIZE_DEFERRED_SIDE changed="+changedWindows.size()+" deferred="+deferredSideCount);
        }
        IWorkbenchService remote=service;if(remote==null||windows.isEmpty()){splitPreview=null;return;}
        // Card removal and rail reflow need new positions, but usually leave every app canvas
        // unchanged. Keep their live frames visible and avoid even a no-op resize request.
        List<CanvasUpdate> updates=new ArrayList<>();
        for(AppWindow w:changedWindows)if(w.display>=0){
            CanvasUpdate update=new CanvasUpdate(w,parallelTransition,fullscreenToggle);
            if(update.legacyFullscreen)w.retainFullscreenFrame(update);else w.clearFullscreenPreview();
            if(update.fullscreenFrame&&w.bufferEdge==0){
                // Let the display's resize traversal see the new buffer size while the View
                // still represents the last consumed frame.
                w.activeSurface.setDefaultBufferSize(update.size.width,update.size.height);
            }
            w.inputResize=update;
            updates.add(update);
        }
        if(updates.isEmpty()){if(!splitCommitting)splitPreview=null;return;}
        resizing=true;int generation=++canvasGeneration;
        for(AppWindow w:changedWindows)if(w.ready&&!keepLive&&!fullscreenToggle){w.cover.showStatus("正在调整窗口");}
        worker.execute(()->{
            boolean success=true;
            for(CanvasUpdate update:updates){
                Bundle resized;
                try{resized=resizeLiveCanvas(remote,update);}
                catch(Exception e){resized=Bundle.EMPTY;}
                success&=resized.getBoolean("success");
                Bundle response=resized;
                main.post(()->canvasResized(update,response,alignFullscreenCanvas));
            }
            boolean allSucceeded=success;
            main.post(()->{
                if(ending||generation!=canvasGeneration)return;resizing=false;
                if(!allSucceeded){
                    if(!fullscreenToggle){
                        logicalWidth=oldWidth;logicalHeight=oldHeight;density=oldDensity;
                        for(CanvasUpdate update:updates)if(update.window.requestedCanvas==update.size)update.window.requestedCanvas=null;
                        if(wholeScene)for(AppWindow w:windows)if(w.bufferEdge==0)resizeSurface(w,false,false);
                    }
                    Toast.makeText(this,fullscreenToggle?"部分应用未能调整窗口尺寸":"应用方向调整失败，请退出后重新进入",Toast.LENGTH_LONG).show();
                }

                for(AppWindow w:windows)w.showFrame();arrange((liveReflow||animate)&&(!fullscreenToggle||!paused&&!stopped));saveState();focusCurrent();finishSplitPreview();scheduleLoads();syncRailActivity();
            });
        });
    }
    private Bundle resizeLiveCanvas(IWorkbenchService remote,CanvasUpdate update)throws android.os.RemoteException{
        CanvasSize size=update.size;
        try{
            Bundle reconfigured=remote.reconfigureLiveWindow(
                    update.display,size.width,size.height,size.density,update.legacyFullscreen,update.ignoreRestrictions,session);
            if(reconfigured!=null)return reconfigured;
        }catch(android.os.RemoteException ignored){
            // A helper retained from a previous build can still handle an ordinary resize.
        }
        if(update.legacyFullscreen)try{
            return remote.resizeLiveWindowForFullscreen(update.display,size.width,size.height,size.density,session);
        }catch(android.os.RemoteException ignored){
        }
        return remote.resizeLiveWindow(update.display,size.width,size.height,size.density,session);
    }
    private void canvasResized(CanvasUpdate update,Bundle resized,boolean alignFullscreenCanvas){
        AppWindow w=update.window;
        if(!ending&&!w.removed&&w.display==update.display){
            boolean success=resized.getBoolean("success");
            if(success){
                w.openedIgnoreRestrictions=update.ignoreRestrictions;
                int updatedDisplay=resized.getInt("displayId",update.display);
                if(updatedDisplay>0&&updatedDisplay!=w.display){
                    focusGate.invalidate();
                    railActivity.forget(w.display);railActivity.forget(updatedDisplay);
                    w.display=updatedDisplay;
                    update.effectiveDisplay=updatedDisplay;
                    w.activityPaused=false;w.pauseEscapeGuard.onResumedOrReset();railActivityFailed=false;
                    w.portraitLayout.reset();w.portraitSourceValid=false;w.portraitImeKnown=false;
                    w.portraitImeVisible=false;w.portraitProbedAt=0;
                }
            }
            if(resized.getBoolean("resumed")){
                w.resumeRailFrameForResize(resized.getLong("frameAfterNanos",System.nanoTime()));
                w.pauseFrameGate.resizeResumed(update.frames,w.frames);railActivity.resumed(w.display);w.activityPaused=false;w.pauseEscapeGuard.onResumedOrReset();railActivityFailed=false;applyFrame();main.post(this::syncRailActivity);
            }
            if(update.revision==w.canvasRevision){
                if(success&&(w.bufferEdge>0||update.fullscreenFrame)){
                    long frameAfter=resized.getLong("frameAfterNanos");
                    w.canvasCommits.add(update.size,frameAfter);
                    w.commitCanvasFrame();
                    if(w.fullscreenPreviewUpdate==update){
                        w.fullscreenPreviewAfter=(frameAfter>0?frameAfter:System.nanoTime())+update.previewSettleMs*1_000_000L;
                        w.revealFullscreenFrame();
                        main.postDelayed(()->{if(w.fullscreenPreviewUpdate==update)w.clearFullscreenPreview();},update.previewSettleMs+LEGACY_FULLSCREEN_PREVIEW_GRACE_MS);
                    }
                    if(update.deferInteraction&&w.requestedCanvas==update.size){
                        main.postDelayed(()->deferCanvasInteraction(update),INTERACTION_FRAME_GRACE_MS);
                    }
                }else if(w.requestedCanvas==update.size){
                    if(success&&w.bufferEdge==0&&!update.fullscreenFrame){
                        if(alignFullscreenCanvas){
                            w.layoutCanvas(update.size);
                            applyFrame();
                        }else w.applyCanvasSize(update.size);
                        if(parallelMode()&&parallelTile(w)>=0){
                            w.layout(w.getLeft(),w.getTop(),w.getLeft()+w.canvasWidth,w.getTop()+w.canvasHeight);
                            applyParallelWindowPose(w);
                        }
                    }
                    if(update.fullscreenFrame){
                        w.fullscreenCanvasFailed=true;
                        w.sizeRenderTarget();
                    }
                    w.requestedCanvas=null;
                    if(w.fullscreenPreviewUpdate==update)w.clearFullscreenPreview();
                }
            }
        }
        if(w.inputResize==update&&(!update.fullscreenFrame||w.requestedCanvas!=update.size))w.inputResize=null;
    }
    private final class CanvasUpdate{
        final AppWindow window;final int display,frames;int effectiveDisplay;final CanvasSize size;final int revision;
        final boolean splitResize,fullscreenFrame,legacyFullscreen,deferInteraction,ignoreRestrictions;
        final long previewSettleMs;
        CanvasUpdate(AppWindow w,boolean parallelTransition,boolean fullscreenToggle){
            window=w;display=w.display;effectiveDisplay=w.display;frames=w.frames;
            size=w.requestedCanvas!=null?w.requestedCanvas:CanvasSize.nativeDisplay(w.canvasWidth,w.canvasHeight,w.canvasDensity);
            revision=w.canvasRevision;splitResize=w.bufferEdge>0&&splitCommitting&&previewing(w);
            ignoreRestrictions=w.plannedIgnoreRestrictions;
            fullscreenFrame=fullscreenToggle&&w.ready&&w.requestedCanvas!=null&&w.activeSurface!=null;
            legacyFullscreen=fullscreenFrame&&w.bufferEdge==0&&android.os.Build.VERSION.SDK_INT==android.os.Build.VERSION_CODES.R;
            // A second legacy reattach can still be drawing the interrupted system transition.
            previewSettleMs=w.fullscreenPreview!=null?LEGACY_FULLSCREEN_REVERSE_SETTLE_MS:LEGACY_FULLSCREEN_SETTLE_MS;
            deferInteraction=fullscreenFrame||splitResize||w.bufferEdge>0&&(parallelMode()||parallelTransition);
        }
    }
    private void deferCanvasInteraction(CanvasUpdate update){
        AppWindow w=update.window;
        if(ending||w.removed||w.display!=update.effectiveDisplay||w.canvasRevision!=update.revision||w.requestedCanvas!=update.size)return;
        if(w.canvasCommits.deferInteraction()){
            if(w.inputResize==update)w.inputResize=null;
            String transition=update.fullscreenFrame?"FULLSCREEN":update.splitResize?"SPLIT":"PARALLEL";
            android.util.Log.i("WorkbenchScene",transition+"_FRAME_DEFERRED display="+update.effectiveDisplay+" revision="+update.revision);
            updateSplitDivider();syncRailActivity();
        }
    }
    private boolean resizeSurface(AppWindow w,boolean preserveDensity,boolean fullscreenCanvas){
        return resizeSurface(w,preserveDensity,fullscreenCanvas,false);
    }
    private boolean resizeSurface(AppWindow w,boolean preserveDensity,boolean fullscreenCanvas,boolean deferFallback){
        // Only the primary card fills the scene in workspace fullscreen and adapts its canvas;
        // side cards keep their existing canvas and only letterbox inside the rail slot.
        WorkspaceCard card=slots.card(w.id);
        int tile=parallelMode()&&card!=null?parallelTiles.indexOf(card.id):-1;
        // A new open may need a canvas before a hidden parallel card can be shown.
        if(parallelMode()&&tile<0&&w.getLayoutParams()!=null&&(w.qualityChosen||w.failed))return false;
        StageLayout canvas=tile>=0?layout():canvasLayout(fullscreenCanvas&&slots.primaryCard(w.id));
        StageLayout.Bounds cardCanvas=tile>=0?parallelLayout(false).tile(tile):canvas.canvasTarget(0,0);
        if((!w.failed||w.display>=0)&&shouldAutoLoad(w))ensureCanvasQuality(w,cardCanvas);
        StageLayout.Bounds pane=tile>=0?ParallelLayout.member(cardCanvas,memberIndex(w,card),card,dp(ParallelLayout.MEMBER_GUTTER_DP)):memberInCard(w,card,canvas,cardCanvas);
        boolean nativePixels=nativePixelCanvas(w);
        int paneWidth=Math.max(1,nativePixels?(int)Math.floor(pane.width()):Math.round(pane.width()));
        int paneHeight=Math.max(1,nativePixels?(int)Math.floor(pane.height()):Math.round(pane.height()));
        if(w.ready&&w.display>=0&&w.portraitImeVisible&&!w.portraitChoiceChanged
                &&!applyingFullscreenLayout&&!applyingImeCompatResize&&!applyingStyleLayout&&splitPreview==null&&!liveReflow&&w.getLayoutParams()!=null){
            boolean wasLandscapePane=w.portraitCanvas||w.canvasWidth>w.canvasHeight;
            if(wasLandscapePane==(paneWidth>paneHeight))return false;
        }
        int cardWidth=Math.max(1,nativePixels?(int)Math.floor(cardCanvas.width()):Math.round(cardCanvas.width()));
        int cardHeight=Math.max(1,nativePixels?(int)Math.floor(cardCanvas.height()):Math.round(cardCanvas.height()));
        int displayDensity=getResources().getDisplayMetrics().densityDpi;
        android.graphics.Rect nativeBounds=getWindowManager().getMaximumWindowMetrics().getBounds();
        boolean disallowPortraitWindow=parallelMode()||(card!=null&&card.effectiveFreeform());
        ViewportPlanner.Plan plan=ViewportPlanner.plan(
                paneWidth,paneHeight,cardWidth,cardHeight,
                nativeBounds.width(),nativeBounds.height(),displayDensity,
                nativePixels,disallowPortraitWindow,
                android.os.Build.MANUFACTURER,android.os.Build.DEVICE,android.os.Build.VERSION.SDK_INT,
                w.capabilitySignals,w.displayProfile,w.portraitLayout);
        CanvasSize size=plan.canvas();
        boolean localIme=w.bufferEdge==0&&w.plannedBufferEdge==0
                &&!LiveCanvasPolicy.stableCanvasAllowed(android.os.Build.MANUFACTURER,android.os.Build.DEVICE,
                        android.os.Build.VERSION.SDK_INT,w.packageName);
        size=ImeCanvasCompat.alignWidthIfNeeded(size,nativeBounds.width(),nativeBounds.height(),
                displayDensity,nativePixels,localIme,card!=null&&card.effectiveFreeform(),activeDefaultIme);
        boolean imeAligned=size!=plan.canvas();
        if(w.qualityChosen&&w.bufferEdge==0&&w.plannedBufferEdge==0
                &&!WindowCanvasPolicy.requiresNativeCanvas(android.os.Build.MANUFACTURER,w.component)){
            canvasBudget.updatePixels(w.id,(long)size.width*size.height);
        }
        w.plannedShape=plan.shape();
        w.appTier=plan.tier();
        w.plannedIgnoreRestrictions=plan.ignoreSizeRestrictions();
        CanvasSize prior=w.requestedCanvas;
        int previousWidth=prior==null?w.canvasWidth:prior.width,previousHeight=prior==null?w.canvasHeight:prior.height,
                previousDensity=prior==null?w.canvasDensity:prior.density;
        boolean previousPortrait=prior==null?w.portraitCanvas:prior.portraitCompatibility;
        if(w.display>=0){
            size=ViewportPlanner.stabilizeDensity(size,previousDensity,
                    w.explicitDensityChange||applyingImeCompatResize||imeAligned);
        }
        w.explicitDensityChange=false;
        boolean ignoreChanged=w.display>=0&&w.ready&&w.bufferEdge==0
                &&android.os.Build.VERSION.SDK_INT>=36&&w.openedIgnoreRestrictions!=w.plannedIgnoreRestrictions;
        boolean changed=!size.matches(previousWidth,previousHeight,previousDensity,previousPortrait)||ignoreChanged;
        if(!changed&&w.getLayoutParams()!=null)return false;
        if(w.display<0){
            if(w.requested){
                w.reflowAfterOpen=true;
                return false;
            }
            w.requestedCanvas=null;
            w.applyCanvasSize(size);
        }
        else if(w.ready&&(w.bufferEdge>0||deferFallback||prior!=null||tile>=0&&preserveDensity
                ||size.portraitCompatibility!=previousPortrait||ignoreChanged)){
            w.canvasRevision++;w.canvasCommits.clear();w.requestedCanvas=size;
        }
        else if(preserveDensity)w.requestedCanvas=size;
        else w.applyCanvasSize(size);
        return changed;
    }
    private StageLayout.Bounds memberInCard(AppWindow w,WorkspaceCard card,StageLayout geometry,StageLayout.Bounds bounds){
        return card.effectiveFreeform()?geometry.freeMember(bounds,card.placements.get(w.windowId)):
                geometry.member(bounds,memberIndex(w,card),card.weights,card.axis);
    }
    private StageLayout.Bounds memberBounds(AppWindow w,StageLayout.Bounds cardBounds){
        WorkspaceCard card=slots.card(w.id);if(card==null)return cardBounds;
        if(previewing(w))card=splitPreview;
        if(card.effectiveFreeform())return layout().freeMember(cardBounds,card.placements.get(w.windowId));
        if(card.apps.size()>1){StageLayout canvas=canvasLayout();StageLayout.Bounds reference=canvas.canvasTarget(0,0);
            StageLayout.Bounds member=canvas.member(reference,memberIndex(w,card),card.weights,card.axis);
            return presentation.workspaceFullscreen()&&slots.primaryCard(w.id)?StageLayout.mapMemberFill(cardBounds,reference,member):StageLayout.mapMember(cardBounds,reference,member);}
        return layout().member(cardBounds,memberIndex(w,card),card.weights,card.axis);
    }
    private boolean previewing(AppWindow w){return slots.primaryCard(w.id)&&sameSplitPreview(slots.card(w.id));}
    private boolean previewingMember(AppWindow w){
        if(!previewing(w))return false;
        if(w.requestedCanvas!=null)return true;
        WorkspaceCard card=slots.card(w.id);
        int index=memberIndex(w,card);
        if(index<0||index>=card.weights.size()||index>=splitPreview.weights.size())return false;
        return Math.abs(splitPreview.weights.get(index)-card.weights.get(index))>1e-5f;
    }
    private boolean sameSplitPreview(WorkspaceCard card){
        return splitPreview!=null&&card!=null&&!card.effectiveFreeform()&&splitPreview.id.equals(card.id)
                &&splitPreview.axis==card.axis&&splitPreview.apps.equals(card.apps);
    }
    private int memberIndex(AppWindow w,WorkspaceCard card){for(int i=0;i<card.apps.size();i++)if(card.apps.get(i).id.equals(w.windowId))return i;return 0;}
    private StageLayout.Bounds windowTarget(AppWindow w){
        return windowTarget(w,null);
    }
    private void ensureCanvasQuality(AppWindow w,StageLayout.Bounds cardCanvas){
        if(w.qualityChosen)return;
        int displayDensity=getResources().getDisplayMetrics().densityDpi;
        int cardWidth=Math.max(1,(int)Math.floor(cardCanvas.width())),cardHeight=Math.max(1,(int)Math.floor(cardCanvas.height()));
        CanvasSize nativeFull=CanvasSize.nativePaneWithin(cardWidth,cardHeight,displayDensity,cardWidth,cardHeight);
        CanvasSize legacyFull=CanvasSize.paneWithin(cardWidth,cardHeight,displayDensity,cardWidth,cardHeight);
        android.graphics.Rect bounds=getWindowManager().getMaximumWindowMetrics().getBounds();
        boolean stable=LiveCanvasPolicy.stableCanvasAllowed(android.os.Build.MANUFACTURER,android.os.Build.DEVICE,
                android.os.Build.VERSION.SDK_INT,w.packageName);
        int edge=CanvasSize.stableBufferEdge(bounds.width(),bounds.height(),getResources().getDisplayMetrics().density,slots.size(),style);
        CanvasSize budgetNative=stable?nativeFull:ImeCanvasCompat.alignWidthIfNeeded(
                nativeFull,bounds.width(),bounds.height(),displayDensity,true,true,false,activeDefaultIme);
        long nativeCost=stable?(long)edge*edge:(long)budgetNative.width*budgetNative.height;
        long legacyCost=stable?(long)LiveCanvasArea.BUFFER_EDGE*LiveCanvasArea.BUFFER_EDGE:(long)legacyFull.width*legacyFull.height;
        if(WindowCanvasPolicy.requiresNativeCanvas(android.os.Build.MANUFACTURER,w.component))
            nativeCost=legacyCost=(long)bounds.width()*bounds.height();
        w.nativePixels=canvasBudget.reserve(w.id,nativeCost,legacyCost);
        w.plannedBufferEdge=stable?(w.nativePixels?edge:LiveCanvasArea.BUFFER_EDGE):0;
        w.qualityChosen=true;
    }
    private String readDefaultInputMethod(){
        try{
            String ime=android.provider.Settings.Secure.getString(
                    getContentResolver(),android.provider.Settings.Secure.DEFAULT_INPUT_METHOD);
            return ime==null?"":ime;
        }catch(Throwable ignored){
            return "";
        }
    }
    private void registerDefaultImeObserver(){
        if(defaultImeObserver!=null)return;
        try{
            android.net.Uri uri=android.provider.Settings.Secure.getUriFor(
                    android.provider.Settings.Secure.DEFAULT_INPUT_METHOD);
            if(uri==null)return;
            defaultImeObserver=new android.database.ContentObserver(main){
                @Override public void onChange(boolean selfChange){
                    refreshDefaultInputMethod(true);
                }
            };
            getContentResolver().registerContentObserver(uri,false,defaultImeObserver);
        }catch(Throwable ignored){
            defaultImeObserver=null;
        }
    }
    private void unregisterDefaultImeObserver(){
        if(defaultImeObserver==null)return;
        try{getContentResolver().unregisterContentObserver(defaultImeObserver);}catch(Throwable ignored){}
        defaultImeObserver=null;
    }
    private void refreshDefaultInputMethod(boolean resizeIfChanged){
        String nextIme=readDefaultInputMethod();
        boolean wasWeType=ImeCanvasCompat.isWeTypeIme(activeDefaultIme);
        boolean nowWeType=ImeCanvasCompat.isWeTypeIme(nextIme);
        activeDefaultIme=nextIme;
        if(wasWeType!=nowWeType)pendingImeCompatResize=true;
        if(!resizeIfChanged||!pendingImeCompatResize)return;
        flushPendingImeCompatResize();
    }
    private void flushPendingImeCompatResize(){
        if(!pendingImeCompatResize||ending)return;
        if(!started||paused||stopped||service==null||windows.isEmpty())return;
        if(trackingRail||dockDragging||movingWindow!=null||splitPreview!=null){
            main.removeCallbacks(flushPendingImeCompat);
            main.postDelayed(flushPendingImeCompat,180);
            return;
        }
        pendingImeCompatResize=false;
        main.removeCallbacks(flushPendingImeCompat);
        android.util.Log.i("WorkbenchScene","IME_COMPAT_CHANGED wetype="+ImeCanvasCompat.isWeTypeIme(activeDefaultIme)+" ime="+activeDefaultIme);
        applyingImeCompatResize=true;
        try{
            resizeCanvas(CanvasSize.nativeDisplay(logicalWidth,logicalHeight,density),
                    true,presentation.workspaceFullscreen(),false);
        }finally{
            applyingImeCompatResize=false;
        }
    }
    private boolean nativePixelCanvas(AppWindow w){return w.qualityChosen&&w.nativePixels;}
    private StageLayout.Bounds presentCanvas(StageLayout.Bounds pane,AppWindow w,boolean fill){
        if(w.portraitCanvas)return StageLayout.fitPortraitCanvas(pane,w.canvasWidth,w.canvasHeight,nativePixelCanvas(w));
        if(nativePixelCanvas(w)&&StageLayout.fitsAtNativeScale(pane,w.canvasWidth,w.canvasHeight))
            return StageLayout.fitCanvasAtNativeScale(pane,w.canvasWidth,w.canvasHeight);
        return fill?pane:StageLayout.fitCanvas(pane,w.canvasWidth,w.canvasHeight);
    }
    private StageLayout.Bounds windowTarget(AppWindow w,ParallelLayout tiles){
        if(tiles!=null){
            int index=parallelTile(w);
            if(index>=0){
                WorkspaceCard card=slots.card(w.id);
                StageLayout.Bounds pane=ParallelLayout.member(tiles.tile(index),memberIndex(w,card),card,dp(ParallelLayout.MEMBER_GUTTER_DP));
                return WindowCanvasPolicy.requiresNativeCanvas(android.os.Build.MANUFACTURER,w.component)
                        ? StageLayout.fitCanvas(pane,w.canvasWidth,w.canvasHeight):presentCanvas(pane,w,true);
            }
        }
        StageLayout.Bounds pane=memberBounds(w,target(slots.slotOf(w.id)));
        if(previewingMember(w))return w.portraitCanvas
                ?StageLayout.fitPortraitCanvas(pane,w.canvasWidth,w.canvasHeight,nativePixelCanvas(w)):pane;
        WorkspaceCard card=slots.card(w.id);
        boolean sideCoverCrop=!slots.primaryCard(w.id)&&!w.portraitCanvas
                &&!card.effectiveFreeform()&&card.apps.size()==1
                &&(w.canvasStale||StageLayout.needsCoverCrop(pane.width(),pane.height(),w.canvasWidth,w.canvasHeight));
        boolean fill=sideCoverCrop
                ||slots.primaryCard(w.id)&&!card.effectiveFreeform()
                &&!WindowCanvasPolicy.requiresNativeCanvas(android.os.Build.MANUFACTURER,w.component)
                &&(presentation.workspaceFullscreen()&&!w.fullscreenCanvasFailed
                   ||w.requestedCanvas!=null&&card.id.equals(fullscreenContentCard));
        return presentCanvas(pane,w,fill);
    }
    private boolean canvasSettling(){
        for(AppWindow w:windows)if((!parallelMode()||parallelTile(w)>=0)&&(w.fullscreenPreview!=null||w.requestedCanvas!=null&&!w.canvasCommits.interactionDeferred()))return true;
        return false;
    }

    private boolean imeSceneSettled(){
        WindowInsets insets=scene.getRootWindowInsets();
        return started&&!ending&&!paused&&!stopped&&!externalPicker&&!restoring&&!animating&&lastFrameNanos==0
                &&!resizing&&!layoutDirty&&!canvasSettling()&&!trackingRail&&!dockDragging
                &&movingWindow==null&&splitPreview==null
                &&(insets==null||!insets.isVisible(WindowInsets.Type.ime()))
                &&(activeDialog==null||!activeDialog.isShowing())&&!dockPopover.isShowing();
    }

    private boolean portraitSceneSettled(){
        return imeSceneSettled()&&!parallelMode();
    }

    private void scheduleImeProbe(AppWindow w,long delayMs){
        if(w==null||ending||paused||stopped)return;
        w.portraitProbedAt=0;
        main.removeCallbacks(portraitTick);
        main.postDelayed(portraitTick,delayMs);
    }

    private boolean canProbeActivity(AppWindow w){
        return w!=null&&w.ready&&w.frames>0&&w.display>0&&!w.removed&&!w.closing&&!w.touching&&!w.activityPaused;
    }

    private boolean canInspectPortrait(AppWindow w){
        return canProbeActivity(w)&&!WindowCanvasPolicy.requiresNativeCanvas(android.os.Build.MANUFACTURER,w.component);
    }

    private void checkPortraitCompatibility(){
        if(ending||paused||stopped||windows.isEmpty())return;
        AppWindow focused=inputTarget();
        long probeDelay=activityProbe.nextDelayMs(SystemClock.uptimeMillis(),focused!=null&&focused.portraitImeVisible);
        main.postDelayed(portraitTick,probeDelay);
        if(!imeSceneSettled()){portraitHint.hide();return;}
        if(service==null||portraitProbePending)return;
        AppWindow next=null;
        boolean allowPortrait=!parallelMode();
        List<AppWindow> updates=null;
        for(AppWindow w:windows){
            if(!canInspectPortrait(w))continue;
            if(w.portraitChoiceChanged&&!w.portraitImeVisible){
                w.portraitChoiceChanged=false;
                if(updates==null)updates=new ArrayList<>();
                updates.add(w);
            }
            if(w==focused||allowPortrait&&(w.portraitCanvas||w.displayProfile.mode!=AppDisplayProfile.Mode.AUTO)){
                if(next==null||w.portraitProbedAt<next.portraitProbedAt)next=w;
            }
        }
        if(updates!=null){
            portraitHint.hide();
            resizeCanvas(CanvasSize.nativeDisplay(logicalWidth,logicalHeight,density),true,
                    presentation.workspaceFullscreen(),false,updates);
            if(resizing)return;
        }
        if(allowPortrait)updatePortraitHint(primary());
        else portraitHint.hide();
        if(next==null&&canProbeActivity(focused))next=focused;
        if(next!=null)probePortraitLayout(next);
    }

    private void handleCrossAppHandoff(Bundle report){
        String targetWindowId=report.getString("handoffWindowId");
        AppWindow target=null;
        if(targetWindowId!=null){
            for(AppWindow candidate:windows)if(targetWindowId.equals(candidate.windowId)){target=candidate;break;}
        }
        if(target==null||target.removed||target.closing||!target.ready)return;
        if(report.getBoolean("handoffResumed")){
            long frameAfter=report.getLong("handoffFrameAfterNanos",System.nanoTime());
            target.awaitRailFrame(frameAfter);
            railActivity.resumed(target.display);
            target.activityPaused=false;target.pauseEscapeGuard.onResumedOrReset();
            railActivityFailed=false;
            applyFrame();
        }
        lastTouchUpAt=0;
        android.util.Log.i("WorkbenchScene","CROSS_APP_SELECT window="+target.windowId+" display="+target.display);
        select(target);
    }

    private void probePortraitLayout(AppWindow w){
        IWorkbenchService remote=service;
        int display=w.display,revision=w.canvasRevision,width=w.canvasWidth,height=w.canvasHeight;
        int inputGeneration=w.portraitInputGeneration;
        w.portraitProbedAt=SystemClock.uptimeMillis();
        portraitProbePending=true;
        worker.execute(()->{
            Bundle response;
            try{response=remote.liveActivityLayout(display,session);}
            catch(Exception error){response=Bundle.EMPTY;}
            Bundle report=response;
            main.post(()->{
                portraitProbePending=false;
                if(ending||paused||stopped||service!=remote)return;
                if(report!=null&&report.getBoolean("handoff")){
                    handleCrossAppHandoff(report);
                    return;
                }
                if(!w.removed&&!w.closing&&w.display==display&&report!=null
                        &&report.containsKey("requestedOrientation")){
                    w.requestedOrientation=report.getInt("requestedOrientation",
                            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                    syncAppRequestedOrientation();
                }
                if(windows.size()>1&&w==inputTarget()&&lastTouchUpAt>0){
                    long sinceTouch=SystemClock.uptimeMillis()-lastTouchUpAt;
                    if(sinceTouch>=150&&sinceTouch<700){
                        lastTouchUpAt=0;
                        main.removeCallbacks(portraitTick);
                        main.postDelayed(portraitTick,350);
                    }
                }
                if(!imeSceneSettled()||!canInspectPortrait(w)
                        ||w.display!=display||revision!=w.canvasRevision||width!=w.canvasWidth||height!=w.canvasHeight
                        ||inputGeneration!=w.portraitInputGeneration)return;
                String component=report==null?null:report.getString("component");
                w.portraitSourceValid=component!=null&&report.getBoolean("success")
                        &&report.getInt("canvasWidth")==width&&report.getInt("canvasHeight")==height
                        &&report.getInt("densityDpi")==w.canvasDensity;
                boolean previousIme=w.portraitImeVisible;
                w.portraitImeKnown=report!=null&&report.containsKey("imeVisible");
                w.portraitImeVisible=report!=null&&report.getBoolean("imeVisible");
                if(previousIme!=w.portraitImeVisible)w.syncOutline();
                if(!parallelMode()&&w.portraitSourceValid&&!w.portraitImeVisible){
                    PortraitCompatibility.ActivityLayout layout=new PortraitCompatibility.ActivityLayout(component,
                            report.getBoolean("fixedPortrait"),report.getBoolean("letterboxed"),
                            report.getInt("left"),report.getInt("top"),report.getInt("right"),report.getInt("bottom"));
                    if(w.portraitLayout.observe(layout,width,height))
                        w.portraitChoiceChanged=true;
                }
                if(!parallelMode()&&w==primary())updatePortraitHint(w);
            });
        });
    }

    private void syncAppRequestedOrientation(){
        if(rotationController==null)return;
        AppWindow mainWindow=parallelMode()?null:primary();
        WorkspaceCard card=mainWindow==null?null:slots.card(mainWindow.id);
        boolean singlePrimary=mainWindow!=null&&card!=null&&card.apps.size()==1;
        rotationController.setAppRequestedOrientation(
                singlePrimary?mainWindow.id:-1,
                singlePrimary?mainWindow.requestedOrientation:android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }

    private void updatePortraitHint(AppWindow w){
        WorkspaceCard card=w==null?null:slots.card(w.id);
        if(!canInspectPortrait(w)||card==null||card.effectiveFreeform()
                ||!w.portraitImeKnown||w.portraitImeVisible||w.portraitChoiceChanged
                ||savingPortraitChoices.contains(w.packageName)){
            portraitHint.hide();return;
        }
        AppDisplayProfile savedProfile=displayProfiles.getOrDefault(w.packageName,AppDisplayProfile.DEFAULT);
        if(w.portraitCanvas){
            StageLayout.Bounds outer=memberBounds(w,target(0)),content=windowTarget(w);
            if(!presentation.workspaceFullscreen()&&!w.portraitFullscreenHintDismissed
                    &&PortraitCompatibility.needsMoreHeight(w.canvasWidth,getResources().getDisplayMetrics().densityDpi)){
                portraitHint.show(outer,content,PortraitLayoutHint.Mode.SUGGEST_FULLSCREEN,
                        ()->{if(primary()==w&&portraitSceneSettled())setFullscreen(true);},
                        ()->{w.portraitFullscreenHintDismissed=true;portraitHint.hide();});
                return;
            }
            if(!w.expandHintDismissed&&ViewportPlanner.shouldPromptExpandToFill(
                    w.appTier,w.plannedShape,!savedProfile.isDefault(),outer,content)){
                AppDisplayProfile.Mode keepMode=w.plannedShape==ViewportPlanner.Shape.MODERATE_3_4
                        ?AppDisplayProfile.Mode.MODERATE:AppDisplayProfile.Mode.PORTRAIT;
                portraitHint.show(outer,content,PortraitLayoutHint.Mode.SUGGEST_FILL,
                        ()->chooseDisplayModeFromHint(w,AppDisplayProfile.Mode.FILL),
                        ()->{w.expandHintDismissed=true;chooseDisplayModeFromHint(w,keepMode);});
                return;
            }
        }else if(w.portraitSourceValid&&savedProfile.mode==AppDisplayProfile.Mode.AUTO
                &&w.portraitLayout.isNarrowLetterbox(w.canvasWidth,w.canvasHeight,w.canvasDensity)
                &&w.portraitLayout.canAdapt(w.canvasWidth,w.canvasHeight,w.canvasDensity)){
            StageLayout.Bounds pane=windowTarget(w);
            portraitHint.show(pane,w.portraitLayout.content(pane,w.canvasWidth,w.canvasHeight),
                    PortraitLayoutHint.Mode.SUGGEST_PORTRAIT,
                    ()->chooseDisplayModeFromHint(w,AppDisplayProfile.Mode.PORTRAIT),
                    ()->chooseDisplayModeFromHint(w,AppDisplayProfile.Mode.FILL));
            return;
        }
        portraitHint.hide();
    }

    private void chooseDisplayModeFromHint(AppWindow w,AppDisplayProfile.Mode mode){
        if(primary()==w&&portraitSceneSettled()&&canInspectPortrait(w)){
            AppDisplayProfile currentProfile=displayProfiles.getOrDefault(w.packageName,AppDisplayProfile.DEFAULT);
            saveDisplayProfile(w.packageName,currentProfile.withMode(mode));
        }
    }

    private void saveDisplayProfile(String packageName,AppDisplayProfile profile){
        if(!savingPortraitChoices.add(packageName))return;
        portraitHint.hide();
        persistence.setDisplayProfile(packageName,profile,library->{
            savingPortraitChoices.remove(packageName);
            if(ending)return;
            portraitChoices=library.portraitChoices;
            displayProfiles=library.displayProfiles;
            AppDisplayProfile committed=displayProfiles.getOrDefault(packageName,AppDisplayProfile.DEFAULT);
            for(AppWindow candidate:windows){
                if(!candidate.removed&&candidate.packageName.equals(packageName)){
                    candidate.displayProfile=committed;
                    candidate.portraitChoice=committed.toPortraitChoice();
                    candidate.portraitChoiceChanged=true;
                    candidate.explicitDensityChange=true;
                    candidate.portraitFullscreenHintDismissed=false;
                    candidate.expandHintDismissed=false;
                    candidate.portraitProbedAt=0;
                }
            }
            if(!paused&&!stopped){main.removeCallbacks(portraitTick);main.post(portraitTick);}
        },message->{
            savingPortraitChoices.remove(packageName);
            if(!ending)Toast.makeText(this,message,Toast.LENGTH_LONG).show();
        });
    }
    private void finishSplitPreview(){
        if(!splitCommitting||resizing||splitDivider.dragging())return;
        for(AppWindow w:windows)if(w.requestedCanvas!=null&&previewing(w))return;
        splitCommitting=false;if(splitPreview!=null){splitPreview=null;arrange(true);}
    }
    private StageLayout.Bounds currentCardBounds(WorkspaceCard card){
        float left=Float.POSITIVE_INFINITY,top=Float.POSITIVE_INFINITY,right=Float.NEGATIVE_INFINITY,bottom=Float.NEGATIVE_INFINITY;
        for(AppWindow member:windows){
            if(slots.card(member.id)!=card)continue;
            float x=(float)(member.x.value+member.sweep.value),y=(float)(member.y.value+member.sweepY.value);
            left=Math.min(left,x);top=Math.min(top,y);right=Math.max(right,x+(float)member.width.value);bottom=Math.max(bottom,y+(float)member.height.value);
        }
        return new StageLayout.Bounds(left,top,right,bottom);
    }
    private List<AppWindow> cardMembers(AppWindow w){
        List<AppWindow> result=new ArrayList<>();WorkspaceCard card=slots.card(w.id);for(AppWindow member:windows)if(slots.card(member.id)==card)result.add(member);return result;
    }
    private String cardName(AppWindow w){
        WorkspaceCard card=slots.card(w.id);if(card==null)return w.name;
        if(namingDefinition!=draft.snapshot()||namingCount!=windows.size()){
            namingDefinition=draft.snapshot();namingCount=windows.size();cardNames.clear();
            for(WorkspaceCard item:namingDefinition.cards){List<String> names=new ArrayList<>();
                for(cn.paperfly.workbench.model.AppTarget app:item.apps)for(AppWindow member:windows)if(member.windowId.equals(app.id))names.add(member.name);
                cardNames.put(item.id,android.text.TextUtils.join(" + ",names));}
        }
        return cardNames.getOrDefault(card.id,w.name);
    }
    private void saveState(){
        List<String> components=new ArrayList<>(windows.size());
        if(!BuildConfig.DEBUG){
            for(int i=0;i<slots.size();i++)for(AppWindow w:windows)if(slots.slotOf(w.id)==i)components.add(w.windowId);
            if(draft!=null&&started){
                draft.orderVisible(components);
                queueWorkspaceSave();
            }
            return;
        }
        org.json.JSONArray stats=new org.json.JSONArray();
        AppWindow inputFocus=inputTarget();
        for(int i=0;i<slots.size();i++)for(AppWindow w:windows)if(slots.slotOf(w.id)==i){
            components.add(w.windowId);
            try{stats.put(new org.json.JSONObject().put("name",w.name).put("slot",i).put("display",w.display).put("frames",w.frames)
                    .put("component",w.component).put("windowId",w.windowId).put("logicalWidth",w.canvasWidth).put("logicalHeight",w.canvasHeight).put("bufferEdge",w.bufferEdge).put("cardId",slots.card(w.id).id).put("focused",slots.primary()==w.id).put("x",w.x.value).put("y",w.y.value).put("width",w.width.value)
                    .put("parallelTile",parallelMode()?parallelTile(w):-1).put("inputFocused",w==inputFocus)
                    .put("corners",projectedCorners(w,w.canvasWidth,w.canvasHeight)));}catch(Exception ignored){}
        }
        if(draft!=null&&started){
            draft.orderVisible(components);
            queueWorkspaceSave();
        }
        org.json.JSONObject card=new org.json.JSONObject();try{StageLayout.Bounds b=target(Math.max(1,slots.size()));card.put("x",b.left).put("y",b.top).put("width",addCard.getLayoutParams().width).put("height",addCard.getLayoutParams().height).put("visible",addCard.getVisibility()==View.VISIBLE)
                    .put("corners",projectedCorners(addCard,addCard.getLayoutParams().width,addCard.getLayoutParams().height));}catch(Exception ignored){}
        getSharedPreferences("workspace",MODE_PRIVATE).edit().putString("visible_components",new org.json.JSONArray(components).toString())
                .putString("live_scene",stats.toString()).putBoolean("canvas_resizing",resizing).putInt("animation_frames",animationFrames)
                .putBoolean("live_fullscreen",presentation.workspaceFullscreen()).putBoolean("live_parallel",parallelMode())
                .putBoolean("live_parallel_controls_collapsed",parallelMode()&&!presentation.parallelControlsVisible())
                .putBoolean("live_parallel_edge_hidden",parallelMode()&&presentation.parallelEdgeHidden())
                .putInt("parallel_pair_axis",presentation.parallelPairAxis())
                .putFloat("parallel_columns",presentation.parallelFraction(Axis.COLUMNS)).putFloat("parallel_rows",presentation.parallelFraction(Axis.ROWS))
                .putFloat("parallel_trailing_rows",presentation.parallelFraction(Axis.TRAILING_ROWS))
                .putInt("scene_width",scene.getWidth()).putInt("scene_height",scene.getHeight())
                .putString("rail_add",card.toString()).apply();
    }
    private void queueWorkspaceSave(){
        if(draft==null||!started)return;
        WorkspaceDefinition snapshot=draft.snapshot();
        if(snapshot!=lastQueuedDraft){lastQueuedDraft=snapshot;persistence.saveCurrent(snapshot,this::saveFailed);}
    }
    private org.json.JSONArray projectedCorners(View view,int width,int height)throws org.json.JSONException{
        float[] points={0,0,width,0,width,height,0,height};view.getMatrix().mapPoints(points);
        org.json.JSONArray result=new org.json.JSONArray();for(int i=0;i<points.length;i++)result.put(points[i]+(i%2==0?view.getLeft():view.getTop()));return result;
    }
    private void showWorkbenchDialog(android.app.Dialog dialog){
        portraitHint.hide();
        dismissDockInteraction();
        if(dialog instanceof WorkbenchDialog)((WorkbenchDialog)dialog).preferHostSurface();
        activeDialog=dialog;syncParallelEdgeGesture();
        dialog.setOnDismissListener(d->{
            if(activeDialog==dialog)activeDialog=null;
            if(stageMenuDialog==dialog){stageMenuDialog=null;setParallelControlsVisible(false);}
            if(memoryDialog==dialog){memoryDialog=null;memoryRows=null;powerRows=null;}
            if(!memoryPolicy().active())main.removeCallbacks(memoryTick);
            if(!powerMonitoringActive())main.removeCallbacks(powerTick);
            recoverAfterDialog();
        });dialog.show();backGesture.watchDialog(dialog);focusPicker();updateDockHold();
    }
    private void manageWorkspaces(){if(draft==null)return;saveState();new WorkspaceManager(this,draft.snapshot(),this::showWorkbenchDialog,this::applyDefinition).display();}
    private void editStyle(){if(draft!=null)WorkspaceStylePanel.show(this,style,parallelMode(),this::showWorkbenchDialog,this::applyAppearance,this::chooseBackground);}
    private void applyAppearance(WorkspaceStyle value,boolean parallel){
        boolean modeChanged=presentation.setParallelMode(parallel);
        if(modeChanged){
            saveMenuPreferences();
            parallelLayoutChanged=true;
            if(splitDivider!=null)splitDivider.cancel();
            splitCommitting=false;splitPreview=null;pendingSelection=-1;
            onParallelModeChanged();
            liveReflow=true;
        }
        if(value!=style)applyStyle(value);
        else if(modeChanged){layoutDirty=true;relayout(true);}
    }
    private void setRailHidden(boolean hidden){
        if(ending||style.railHidden==hidden)return;
        applyStyle(style.withRailHidden(hidden));
    }
    private void applyStyle(WorkspaceStyle value){
        boolean railVisibilityChanged=style.railHidden!=value.railHidden;
        boolean newlyHidden=!style.railHidden&&value.railHidden;
        if(railVisibilityChanged)cancelPresentationTouches();
        style=value;draft.style(value);background.apply(this,backdropHost,style);layoutDirty=true;
        applyingStyleLayout=true;
        try{relayout(true);}finally{applyingStyleLayout=false;}
        saveState();
        if(newlyHidden&&!parallelMode())notice("已隐藏侧栏，轻点顶部「···」打开菜单");
    }
    private void chooseBackground(){
        externalPicker=true;imagePicking=true;Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try{startActivityForResult(intent,501);}catch(Exception e){externalPicker=false;imagePicking=false;Toast.makeText(this,"无法打开图片选择器",Toast.LENGTH_LONG).show();}
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);if(request!=501)return;externalPicker=false;imagePicking=false;
        if(result==RESULT_OK&&data!=null&&data.getData()!=null){
            try{getContentResolver().takePersistableUriPermission(data.getData(),Intent.FLAG_GRANT_READ_URI_PERMISSION);
                applyStyle(new WorkspaceStyle(style.backgroundStart,style.backgroundMiddle,style.backgroundEnd,style.portraitRailDp,style.landscapeRailDp,
                        style.maxRailFraction,style.railRight,style.cardMode,style.primaryScale,data.getData().toString(),style.aspectRatio,false,style.topRailInPhonePortrait,style.railHidden));}
            catch(Exception e){Toast.makeText(this,"未能保存图片访问权限，请重新选择",Toast.LENGTH_LONG).show();}
        }
        focusCurrent();
    }
    private void applyDefinition(WorkspaceDefinition definition){
        if(ending)return;presentation.clearPrimaryCanvasRequest();railActivity.invalidate();railActivityFailed=false;stopAnimation();loads.clear(android.os.SystemClock.uptimeMillis());main.removeCallbacks(loadTick);pendingSelection=-1;trackingRail=false;railOffset=0;
        dismissDockInteraction();
        parallelSelection=null;
        if(parallelFocus!=null){keyboard.release(service,session);parallelFocus=null;}
        parallelTiles.clear();
        if(activeDialog!=null)activeDialog.dismiss();
        for(AppWindow w:windows){railActivity.forget(w.display);w.activityPaused=false;w.clearRailFrame();w.cancelTouch();w.removed=true;scene.removeView(w);scene.removeView(w.badge);scene.removeView(w.chrome);}windows.clear();
        draft=new WorkspaceDraft(definition);slots.bind(draft);lastQueuedDraft=definition;persistence.saveCurrent(definition,this::saveFailed);style=definition.style;background.apply(this,backdropHost,style);
        initial=draft.targets();started=false;IWorkbenchService remote=service;
        worker.execute(()->{try{if(remote!=null)remote.closeLiveStage(session);}catch(Exception ignored){}
            main.post(()->{if(!ending){layoutDirty=true;relayout();connect();}});});
    }
    private void editGroup(){
        AppWindow current=primary();if(current==null){pickApp();return;}
        WorkspaceCard card=slots.card(current.id);List<SplitCardPanel.Item> choices=new ArrayList<>();
        for(AppWindow w:windows)if(!slots.primaryCard(w.id)&&slots.representative(w.id)==w.id)choices.add(new SplitCardPanel.Item(w.id,cardName(w)));
        showWorkbenchDialog(SplitCardPanel.create(this,card,cardName(current),choices,
                ()->{slots.splitPrimary();groupChanged();},id->{AppWindow w=byId(id);if(w!=null)resumeRailCard(w,()->{slots.mergeIntoPrimary(id);groupChanged();},null);},
                (ratio,axis)->{slots.splitOptions(ratio,axis);groupChanged();}));
    }
    private void groupChanged(){
        AppWindow w=primary();WorkspaceCard card=w==null?null:slots.card(w.id);
        if(splitCommitting&&(!sameSplitPreview(card)||!splitPreview.weights.equals(card.weights))){
            splitCommitting=false;splitPreview=null;
        }
        railActivity.invalidate();railActivityFailed=false;layoutDirty=true;relayout(true);arrange(true);ensurePrimaryCardLoading();focusCurrent();changed();finishSplitPreview();
    }

    private void splitWindowActions(WorkspaceCard card,int boundary,boolean horizontal,View anchor){
        AppWindow current=primary();
        if(ending||resizing||current==null||!slots.card(current.id).id.equals(card.id)
                ||boundary<0||boundary+1>=card.apps.size())return;
        List<SplitWindowMenu.Item> items=new ArrayList<>();
        for(int i=boundary;i<=boundary+1;i++){
            String windowId=card.apps.get(i).id;
            for(AppWindow w:windows)if(w.windowId.equals(windowId)&&!w.removed&&!w.closing){
                String position=horizontal?(i==boundary?"左侧窗口":"右侧窗口"):(i==boundary?"上方窗口":"下方窗口");
                items.add(new SplitWindowMenu.Item(w.name,position,w.badge.icon.getDrawable(),()->{if(!ending&&!w.removed)remove(w);}));break;
            }
        }
        if(items.size()==2)showWorkbenchDialog(SplitWindowMenu.create(this,anchor,items,this::editGroup));
    }

    private void refreshDock(){
        if(dock==null||draft==null)return;
        WorkspaceOptions options=draft.snapshot().options;
        boolean parallel=parallelMode();
        if(parallel)dockShown=options.dockVisible;
        else{
            dockVisibility.configure(options.dockVisible,options.dockAutoHide);
            dockShown=dockVisibility.visible();
        }
        if(!stageChromeReady()){
            dock.setVisibility(View.INVISIBLE);
            dock.setChromeInteractive(false);
            if(dockReveal!=null)dockReveal.setVisibility(View.GONE);
            updateStageControls();
            return;
        }
        boolean dockAvailable=parallel?presentation.parallelControlsVisible():presentation.showsDock();
        boolean showDock=dockAvailable&&(parallel||dockShown);
        if(!showDock)dismissDockInteraction();
        updateDockHold();
        dock.showParallelExit(parallel,parallelTiles.size()>=2);
        if(parallel){
            dock.setRevealed(showDock);
            dock.setChromeInteractive(showDock);
            if(dockReveal!=null)dockReveal.setVisibility(View.GONE);
        }else renderFullscreenChrome();
        updateStageControls();
        List<StageDock.Item> items=new ArrayList<>();
        if(!parallel||options.dockVisible){
            List<DockModel.Window> running=new ArrayList<>();for(AppWindow w:windows)running.add(new DockModel.Window(w.id,w.component,w.userId));
            List<String> recent=recentAppsForPicker();
            recent.removeIf(component->dockCatalog.get(component,this::refreshDock).unavailable);
            for(DockModel.Entry entry:DockModel.entries(options,running,recent)){
                if(entry.fixed!=null&&entry.fixed.isFolder()){
                    List<StageDock.Item> children=new ArrayList<>();
                    for(DockModel.Entry member:entry.children)children.add(dockAppItem(member));
                    items.add(new StageDock.Item(entry.fixed.id,entry.fixed.name,children));
                }else items.add(dockAppItem(entry));
            }
            if(parallel)items.sort((a,b)->{
                if(a.slot>0!=b.slot>0)return a.slot>0?-1:1;
                return a.slot>0&&b.slot>0?Integer.compare(a.slot,b.slot):0;
            });
        }
        dock.render(items,(item,anchor)->{
            AppWindow w=byId(item.id);
            if(parallelMode()&&!item.isFolder()&&(w==null||parallelTile(w)<0))setParallelControlsVisible(false);
            selectDockItem(item,anchor);
        },this::showDockActions,this::pickApp);
        if(dockPopover.isShowing()){
            for(StageDock.Item item:items)if(item.isFolder())dockPopover.refreshFolder(item);
        }
    }

    private StageDock.Item dockAppItem(DockModel.Entry entry){
        AppWindow w=byId(entry.id);
        DockCatalog.Asset asset=w==null?dockCatalog.get(entry.component,this::refreshDock):null;
        AppWindow focus=parallelMode()?inputTarget():null;
        int tile=w==null?-1:parallelTile(w),members=tile<0?0:slots.card(w.id).apps.size();
        boolean selected=parallelMode()?(w!=null&&w==focus):(w!=null&&slots.primary()==w.id);
        return new StageDock.Item(entry.key,entry.id,entry.component,w==null?asset.name:w.name,
                w==null?asset.icon:w.badge.icon.getDrawable(),selected,entry.section,
                w==null?!asset.unavailable:w.available,tile+1,members);
    }
    private String dockAppLabel(String component){return dockCatalog.get(component,this::refreshDock).name;}
    private List<String> recentAppsForPicker(){
        List<String> recent=new ArrayList<>();
        if(draft!=null)recent.addAll(draft.snapshot().options.recentApps);
        recent.addAll(recentDockApps);
        return recent;
    }
    private void updateDockHold(){
        dockVisibility.hold(paused||dockDragging||dock!=null&&dock.pressing()
                ||dockPopover!=null&&dockPopover.isShowing()||splitDivider!=null&&splitDivider.dragging()
                ||activeDialog!=null&&activeDialog.isShowing());
    }
    private void dismissDockInteraction(){
        if(dock!=null)dock.cancelPress();
        if(dockPopover!=null)dockPopover.dismiss();
        dockDragging=false;
        activeDockDragItem=null;
        if(dock!=null)dock.setDragHidden(false);
        if(dockDragOverlay!=null)dockDragOverlay.clearImmediate();
        updateDockHold();
    }
    private void pinApp(String component,boolean pinned){try{updateOptions(draft.snapshot().options.pin(component,pinned));}catch(IllegalArgumentException error){notice("最多固定 "+WorkspaceOptions.MAX_DOCK_APPS+" 个应用");}}
    private boolean pinnedInDock(String component){
        DockEntry entry=draft.snapshot().options.dockLocation(component);
        return entry!=null&&!entry.isFolder();
    }
    private void launcherActions(String component){WorkbenchDialog dialog=new WorkbenchDialog(this,dockCatalog.get(component,()->{}).name,"Dock 应用",320);
        dialog.row(WorkbenchIcon.Kind.APPS,"打开应用",null,false,false,()->addApp(component));boolean pinned=pinnedInDock(component);
        dialog.row(WorkbenchIcon.Kind.COLLECTION,pinned?"取消固定":"固定到 Dock",null,false,false,()->pinApp(component,!pinned));showWorkbenchDialog(dialog);
    }
    private void dockVisibilityChanged(boolean visible){dockShown=visible;if(dock!=null){refreshDock();arrange(true);}}
    private void loadDockRecents(){
        if(ending||service==null)return;
        dockRecents.load(apps->{
            if(ending)return;
            recentDockApps.clear();
            for(String app:apps)if(!new AppTarget(app).packageName.equals(getPackageName()))recentDockApps.add(app);
            refreshDock();
            if(activeDialog instanceof AppPanel)((AppPanel)activeDialog).refreshRecents();
        },message->{});
    }
    private void updateOptions(WorkspaceOptions options){
        if(ending||draft==null||options==draft.snapshot().options)return;
        StageLayout currentLayout=layout();
        boolean prevDockCanvas=reservesDockCanvas(currentLayout);
        draft.options(options);
        refreshDock();
        if(!parallelMode()&&prevDockCanvas!=reservesDockCanvas(currentLayout)){
            layoutDirty=true;
            relayout(true);
        }
        queueWorkspaceSave();
    }
    private void dockSettings(){
        new DockPreferencesPanel(this,()->draft.snapshot().options,this::updateOptions,
                this::showWorkbenchDialog,this::dockAppLabel,dockFolders,parallelMode()).display();
    }
    private boolean canShowDockPopover(View anchor){
        boolean dockVisible=parallelMode()?presentation.parallelControlsVisible():(dockShown&&presentation.showsDock());
        return !ending&&!paused&&draft!=null&&dockVisible
                &&anchor!=null&&anchor.isAttachedToWindow()&&(activeDialog==null||!activeDialog.isShowing());
    }
    private void selectDockItem(StageDock.Item item,View anchor){
        if(!item.isFolder()){
            activateDockApp(item);
            return;
        }
        if(!canShowDockPopover(anchor))return;
        if(!dockPopover.isShowing())keyboard.release(service,session);
        dockPopover.showFolder(anchor,item,member->{
            dockPopover.dismiss();
            activateDockApp(member);
        },(member,child)->showDockActions(member,anchor));
        updateDockHold();
    }
    private void activateDockApp(StageDock.Item item){
        if(ending||!item.available)return;
        if(item.id>=0){
            AppWindow w=byId(item.id);
            WorkspaceCard card=dockCard(w);
            if(card!=null&&w.available){
                if(parallelMode()&&parallelTiles.needsReplacementTarget(card.id))showParallelSlotPicker(w,null);
                else select(w,()->arrange(true));
            }
        }else addApp(item.component);
        dockVisibility.reveal();
    }
    private void showDockMenu(View anchor,String name,Drawable icon,List<DockPopover.Action> actions){
        if(!canShowDockPopover(anchor))return;
        portraitHint.hide();
        if(!dockPopover.isShowing())keyboard.release(service,session);
        dockPopover.showMenu(anchor,name,icon,actions);
        updateDockHold();
    }
    private void showDockActions(StageDock.Item item,View anchor){
        if(!canShowDockPopover(anchor))return;
        List<DockPopover.Action> actions=new ArrayList<>();
        if(item.isFolder()){
            actions.add(new DockPopover.Action(WorkbenchIcon.Kind.APPS,"编辑文件夹应用",false,()->dockFolders.edit(item.folderId,()->{})));
            actions.add(new DockPopover.Action(WorkbenchIcon.Kind.RENAME,"重命名",false,()->dockFolders.rename(item.folderId,()->{})));
            actions.add(new DockPopover.Action(WorkbenchIcon.Kind.REMOVE,"解散文件夹",false,
                    ()->updateOptions(draft.snapshot().options.dissolveDockFolder(item.folderId))));
        }else{
            WorkspaceCard card=dockCard(byId(item.id));
            if(item.running&&card==null)return;
            DockEntry location=draft.snapshot().options.dockLocation(item.component);
            boolean inFolder=location!=null&&location.isFolder();
            actions.add(new DockPopover.Action(WorkbenchIcon.Kind.FOLDER,inFolder?"移入其他文件夹":"移入文件夹",false,false,
                    ()->chooseDockFolder(item,anchor)));
            String fixed=location==null?"固定到 Dock":inFolder?"移回 Dock 固定区":"取消固定";
            actions.add(new DockPopover.Action(WorkbenchIcon.Kind.CHECK,fixed,false,()->editDockPin(item.component)));
            if(item.component!=null&&!WindowCanvasPolicy.requiresNativeCanvas(android.os.Build.MANUFACTURER,item.component))
                actions.add(new DockPopover.Action(WorkbenchIcon.Kind.APPEARANCE,getString(R.string.window_adapt_title),false,false,
                        ()->showDockDisplayProfileMenu(item,anchor)));
            if(card!=null){
                actions.add(new DockPopover.Action(WorkbenchIcon.Kind.PLUS,"新建此应用窗口",false,
                        ()->withDockWindow(item.id,this::newInstance)));
                if(card.apps.size()>1)actions.add(new DockPopover.Action(WorkbenchIcon.Kind.SPLIT,"移出分屏组",false,
                        ()->withDockWindow(item.id,window->{if(slots.detach(window.id))groupChanged();})));
                actions.add(new DockPopover.Action(WorkbenchIcon.Kind.CLOSE,"关闭此窗口",true,
                        ()->withDockWindow(item.id,this::remove)));
            }
        }
        Drawable icon=item.isFolder()?new WorkbenchIcon(WorkbenchIcon.Kind.FOLDER,WorkbenchUi.MUTED):item.icon;
        showDockMenu(anchor,item.name,icon,actions);
    }
    private void showDockDisplayProfileMenu(StageDock.Item item,View anchor){
        ComponentName parsed=ComponentName.unflattenFromString(item.component);
        if(parsed==null)return;
        String packageName=parsed.getPackageName();
        AppWindow window=byId(item.id);
        AppDisplayProfile profile=window!=null?window.displayProfile
                :displayProfiles.getOrDefault(packageName,AppDisplayProfile.DEFAULT);
        showDockMenu(anchor,getString(R.string.window_adapt_title),item.icon,List.of(
                modeAction(packageName,profile,AppDisplayProfile.Mode.AUTO,R.string.window_mode_auto),
                modeAction(packageName,profile,AppDisplayProfile.Mode.PORTRAIT,R.string.window_mode_portrait),
                modeAction(packageName,profile,AppDisplayProfile.Mode.MODERATE,R.string.window_mode_moderate),
                modeAction(packageName,profile,AppDisplayProfile.Mode.FILL,R.string.window_mode_fill),
                new DockPopover.Action(WorkbenchIcon.Kind.APPEARANCE,
                        getString(R.string.window_scale_entry,scaleLabel(profile.scale)),false,false,
                        ()->showDockScaleChoices(item,anchor,packageName))));
    }
    private DockPopover.Action modeAction(String packageName,AppDisplayProfile current,
            AppDisplayProfile.Mode mode,int labelRes){
        boolean selected=current.mode==mode;
        return new DockPopover.Action(selected?WorkbenchIcon.Kind.CHECK:WorkbenchIcon.Kind.APPEARANCE,
                getString(labelRes),()->saveDisplayProfile(packageName,current.withMode(mode)));
    }
    private void showDockScaleChoices(StageDock.Item item,View anchor,String packageName){
        AppWindow window=byId(item.id);
        AppDisplayProfile profile=window!=null?window.displayProfile
                :displayProfiles.getOrDefault(packageName,AppDisplayProfile.DEFAULT);
        showDockMenu(anchor,getString(R.string.window_scale_title),item.icon,List.of(
                scaleAction(packageName,profile,AppDisplayProfile.Scale.COMPACT,R.string.window_scale_compact),
                scaleAction(packageName,profile,AppDisplayProfile.Scale.STANDARD,R.string.window_scale_standard),
                scaleAction(packageName,profile,AppDisplayProfile.Scale.LARGE,R.string.window_scale_large)));
    }
    private DockPopover.Action scaleAction(String packageName,AppDisplayProfile current,
            AppDisplayProfile.Scale scale,int labelRes){
        boolean selected=current.scale==scale;
        return new DockPopover.Action(selected?WorkbenchIcon.Kind.CHECK:WorkbenchIcon.Kind.APPEARANCE,
                getString(labelRes),()->saveDisplayProfile(packageName,current.withScale(scale)));
    }
    private String scaleLabel(AppDisplayProfile.Scale scale){
        if(scale==AppDisplayProfile.Scale.COMPACT)return getString(R.string.window_scale_compact);
        if(scale==AppDisplayProfile.Scale.LARGE)return getString(R.string.window_scale_large);
        return getString(R.string.window_scale_standard);
    }
    private WorkspaceCard dockCard(AppWindow window){
        return window==null||window.closing||window.removed?null:slots.card(window.id);
    }
    private void withDockWindow(int id,java.util.function.Consumer<AppWindow> action){
        AppWindow w=byId(id);
        if(!ending&&dockCard(w)!=null)action.accept(w);
    }
    private void chooseDockFolder(StageDock.Item item,View anchor){
        WorkspaceOptions options=draft.snapshot().options;
        DockEntry location=options.dockLocation(item.component);
        List<DockPopover.Action> actions=new ArrayList<>();
        for(DockEntry entry:options.dockEntries)if(entry.isFolder()&&entry!=location){
            actions.add(new DockPopover.Action(WorkbenchIcon.Kind.FOLDER,entry.name,false,()->{
                try{updateOptions(draft.snapshot().options.moveToDockFolder(entry.id,item.component));}
                catch(IllegalArgumentException error){dockPinLimit();}
            }));
        }
        actions.add(new DockPopover.Action(WorkbenchIcon.Kind.PLUS,"新建文件夹",false,
                ()->dockFolders.create(item.component,()->{})));
        showDockMenu(anchor,"移入文件夹",new WorkbenchIcon(WorkbenchIcon.Kind.FOLDER,WorkbenchUi.MUTED),actions);
    }
    private void editDockPin(String component){
        WorkspaceOptions options=draft.snapshot().options;
        DockEntry location=options.dockLocation(component);
        try{
            updateOptions(location!=null&&location.isFolder()?options.removeFromDockFolder(location.id,component)
                    :options.pin(component,location==null));
        }catch(IllegalArgumentException error){dockPinLimit();}
    }
    private void dockPinLimit(){notice("最多固定 "+WorkspaceOptions.MAX_DOCK_APPS+" 个应用");}

    private boolean beginDockDrag(StageDock.Item item,View anchor,float rawX,float rawY){
        if(ending||paused||item==null||item.isFolder()||!item.available||scene.getWidth()==0)return false;
        if(!parallelMode()&&(!dockShown||!presentation.showsDock()))return false;
        for(AppWindow w:windows)w.cancelTouch();
        dockDragging=true;
        activeDockDragItem=item;
        updateDockHold();
        scene.getLocationOnScreen(controlLocation);
        float sceneX=rawX-controlLocation[0],sceneY=rawY-controlLocation[1];
        int[] anchorLoc=new int[2];anchor.getLocationOnScreen(anchorLoc);
        float anchorX=anchorLoc[0]-controlLocation[0]+anchor.getWidth()/2f;
        float anchorY=anchorLoc[1]-controlLocation[1]+anchor.getHeight()/2f;
        if(parallelMode()){
            AppWindow source=byId(item.id);
            parallelDropSourceId=source==null?item.component:slots.card(source.id).id;
        }
        dockDragOverlay.begin(item.icon,anchorX,anchorY,sceneX,sceneY,parallelMode()?10f:16f);
        moveDockDrag(rawX,rawY);
        return true;
    }
    private boolean inRailArea(float sx,float sy){
        if(railHidden())return false;
        if(topRail())return sy<=railBottom()+dp(12);
        return style.railRight?sx>scene.getWidth()-railWidth():sx<railWidth();
    }
    private boolean railCardHit(StageLayout.Bounds b,float sx,float sy){
        return topRail()?sx>=b.left&&sx<=b.right:sy>=b.top&&sy<=b.bottom;
    }
    private void moveDockDrag(float rawX,float rawY){
        if(!dockDragging||activeDockDragItem==null)return;
        scene.getLocationOnScreen(controlLocation);
        float sx=rawX-controlLocation[0],sy=rawY-controlLocation[1];
        dockDragOverlay.move(sx,sy);
        if(parallelMode()){
            if(!hitsControl(dock,rawX,rawY))dock.setDragHidden(true);
            String target=parallelDropCardAt(sx,sy);
            setParallelDropTarget(target);
            return;
        }
        if(sy>scene.getHeight()-dp(72)){
            dockDragOverlay.setDropTarget(null,null);
            return;
        }
        AppWindow dragged=byId(activeDockDragItem.id);
        boolean inRail=inRailArea(sx,sy);
        if(inRail){
            AppWindow candidateHit=null;StageLayout.Bounds hitBounds=null;
            for(AppWindow candidate:windows)if(candidate!=dragged&&!candidate.closing&&!slots.primaryCard(candidate.id)){
                StageLayout.Bounds b=target(slots.slotOf(candidate.id));
                if(railCardHit(b,sx,sy)){candidateHit=candidate;hitBounds=b;break;}
            }
            if(candidateHit!=null){
                dockDragOverlay.setDropTarget(hitBounds,"加入 "+cardName(candidateHit)+" 分组");
            }else if(dragged!=null&&slots.primaryCard(dragged.id)&&slots.card(dragged.id).apps.size()>1){
                if(topRail()){
                    dockDragOverlay.setDropTarget(new StageLayout.Bounds(railLeft(),railTop(),railRight(),railBottom()),"移至顶部栏");
                }else{
                    float rl=style.railRight?scene.getWidth()-railWidth()+dp(8):dp(8);
                    dockDragOverlay.setDropTarget(new StageLayout.Bounds(rl,railTop(),rl+railWidth()-dp(16),railBottom()),"移至侧栏");
                }
            }else{
                dockDragOverlay.setDropTarget(null,null);
            }
            return;
        }
        AppWindow main=primary();
        if(main!=null&&(dragged==null||!slots.primaryCard(dragged.id))){
            String label=slots.card(main.id).apps.size()==1?"与 "+cardName(main)+" 分屏":"加入主分屏";
            dockDragOverlay.setDropTarget(target(0),label);
        }else{
            dockDragOverlay.setDropTarget(null,null);
        }
    }
    private void endDockDrag(float rawX,float rawY,boolean commit){
        if(!dockDragging)return;
        StageDock.Item item=activeDockDragItem;
        activeDockDragItem=null;
        scene.getLocationOnScreen(controlLocation);
        float sx=rawX-controlLocation[0],sy=rawY-controlLocation[1];
        if(parallelMode()){
            String destination=commit&&item!=null?parallelDropCardAt(sx,sy):null;
            dock.setDragHidden(false);
            ParallelLayout geometry=parallelLayout(true);
            int insertion=ParallelSession.insertionSlot(destination);
            int drop=insertion>=0?insertion:parallelTiles.indexOf(destination);
            StageLayout.Bounds commitBounds=ParallelSession.ADD_NEW.equals(destination)?parallelDropAddBounds()
                    :(geometry==null||drop<0?null:geometry.tile(drop));
            dockDragging=false;
            parallelDropSourceId=null;
            setParallelDropTarget(null);
            syncParallelEdgeGesture();
            updateDockHold();
            if(destination==null||item==null){dockDragOverlay.cancelBack();return;}
            AppWindow source=byId(item.id);
            boolean added=source==null;
            if(added){
                if(dockCatalog.get(item.component,this::refreshDock).unavailable){dockDragOverlay.cancelBack();return;}
                source=addTarget(new AppTarget(item.component));
            }
            if(source==null){dockDragOverlay.cancelBack();return;}
            WorkspaceCard card=slots.card(source.id);
            if(card==null||card.id.equals(destination)){dockDragOverlay.cancelBack();return;}
            dockDragOverlay.commitTo(commitBounds);
            setParallelControlsVisible(false);
            requestParallelSelection(source,destination,true,added);
            return;
        }
        dock.setDragHidden(false);
        dockDragging=false;
        updateDockHold();
        if(!commit||item==null||sy>scene.getHeight()-dp(72)){dockDragOverlay.cancelBack();return;}
        AppWindow window=byId(item.id);
        if(item.id>=0&&(dockCard(window)==null||!window.available)){dockDragOverlay.cancelBack();return;}
        boolean inRail=inRailArea(sx,sy);
        AppWindow destination=inRail?null:primary();
        StageLayout.Bounds commitBounds=inRail?null:target(0);
        if(inRail)for(AppWindow candidate:windows)if(candidate!=window&&!candidate.closing&&!slots.primaryCard(candidate.id)){
            StageLayout.Bounds bounds=target(slots.slotOf(candidate.id));
            if(railCardHit(bounds,sx,sy)){destination=candidate;commitBounds=bounds;break;}
        }
        boolean valid=inRail?(destination!=null||(window!=null&&slots.primaryCard(window.id)&&slots.card(window.id).apps.size()>1))
                :(destination!=null&&(window==null||!slots.primaryCard(window.id)));
        if(!valid){dockDragOverlay.cancelBack();return;}
        boolean added=window==null;
        if(added){
            if(dockCatalog.get(item.component,this::refreshDock).unavailable){dockDragOverlay.cancelBack();return;}
            window=addTarget(new AppTarget(item.component));
            if(window==null){dockDragOverlay.cancelBack();return;}
        }
        dockDragOverlay.commitTo(commitBounds);
        final AppWindow dragged=window;final AppWindow target=destination;
        Runnable apply=()->{
            if(ending||paused||dragged.removed||dragged.closing||target!=null&&(target.removed||target.closing))return;
            if(inRail){if(target==null)slots.detach(dragged.id);else slots.moveMember(dragged.id,target.id);}
            else if(target!=null&&slots.primaryCard(target.id)&&!slots.primaryCard(dragged.id))slots.moveMember(dragged.id,target.id);
            if(added)pendingSelection=dragged.id;groupChanged();
        };
        resumeRailCard(dragged,()->{if(target!=null&&slots.card(target.id)!=slots.card(dragged.id))resumeRailCard(target,apply,null);else apply.run();},null);
    }
    private boolean handleDockDrag(android.view.DragEvent event){
        if(!(event.getLocalState() instanceof StageDock.Drag)||ending)return false;
        StageDock.Drag drag=(StageDock.Drag)event.getLocalState();
        AppWindow window=byId(drag.id);
        if(parallelMode())return handleParallelDockDrag(event,drag,window);
        int action=event.getAction();
        if(action==android.view.DragEvent.ACTION_DRAG_ENDED){dockDragging=false;updateDockHold();return true;}
        if(paused||!dockShown||!presentation.showsDock())return false;
        if(action==android.view.DragEvent.ACTION_DRAG_STARTED){dockDragging=true;updateDockHold();return true;}
        if(!dockDragging)return false;
        if(action!=android.view.DragEvent.ACTION_DROP)return true;
        if(event.getY()>scene.getHeight()-dp(72))return false;
        if(drag.id>=0&&(dockCard(window)==null||!window.available))return false;
        boolean added=window==null;
        if(added){
            if(dockCatalog.get(drag.component,this::refreshDock).unavailable)return false;
            window=addTarget(new AppTarget(drag.component));
            if(window==null)return false;
        }
        final AppWindow dragged=window;boolean inRail=inRailArea(event.getX(),event.getY());
        AppWindow destination=inRail?null:primary();
        if(inRail)for(AppWindow candidate:windows)if(candidate!=dragged&&!candidate.closing&&!slots.primaryCard(candidate.id)){
            StageLayout.Bounds bounds=target(slots.slotOf(candidate.id));
            if(railCardHit(bounds,event.getX(),event.getY())){destination=candidate;break;}
        }
        final AppWindow target=destination;Runnable apply=()->{
            if(ending||paused||dragged.removed||dragged.closing||target!=null&&(target.removed||target.closing))return;
            if(inRail){if(target==null)slots.detach(dragged.id);else slots.moveMember(dragged.id,target.id);}
            else if(target!=null&&slots.primaryCard(target.id)&&!slots.primaryCard(dragged.id))slots.moveMember(dragged.id,target.id);
            if(added)pendingSelection=dragged.id;groupChanged();
        };
        resumeRailCard(dragged,()->{if(target!=null&&slots.card(target.id)!=slots.card(dragged.id))resumeRailCard(target,apply,null);else apply.run();},null);
        return true;
    }
    private boolean handleParallelDockDrag(android.view.DragEvent event,StageDock.Drag drag,AppWindow source){
        switch(event.getAction()){
            case android.view.DragEvent.ACTION_DRAG_STARTED:
                dockDragging=true;
                parallelDropSourceId=source==null?drag.component:slots.card(source.id).id;
                parallelDropDebug="START source="+parallelDropSourceId+" size="+parallelTiles.size();
                if(BuildConfig.DEBUG)getSharedPreferences("workspace",MODE_PRIVATE).edit().putString("parallel_drop_debug",parallelDropDebug).apply();
                return true;
            case android.view.DragEvent.ACTION_DRAG_LOCATION:
                markParallelDragTravel(event,drag);
                String locationTarget=parallelDropCardAt(event.getX(),event.getY());
                parallelDropDebug="LOC x="+event.getX()+" y="+event.getY()+" source="+parallelDropSourceId
                        +" size="+parallelTiles.size()+" target="+locationTarget;
                setParallelDropTarget(locationTarget);
                return true;
            case android.view.DragEvent.ACTION_DRAG_EXITED:
                drag.moved=true;
                parallelDropDebug="EXIT source="+parallelDropSourceId;
                setParallelDropTarget(null);
                return true;
            case android.view.DragEvent.ACTION_DROP:
                markParallelDragTravel(event,drag);
                String destination=parallelDropCardAt(event.getX(),event.getY());
                parallelDropDebug="DROP x="+event.getX()+" y="+event.getY()+" source="+parallelDropSourceId
                        +" size="+parallelTiles.size()+" target="+destination;
                if(destination==null)return false;
                boolean added=source==null;
                if(added)source=addTarget(new AppTarget(drag.component));
                if(source==null)return false;
                WorkspaceCard card=slots.card(source.id);
                if(card==null||card.id.equals(destination))return false;
                setParallelControlsVisible(false);
                requestParallelSelection(source,destination,true,added);
                return true;
            case android.view.DragEvent.ACTION_DRAG_ENDED:
                dockDragging=false;
        activeDockDragItem=null;
        if(dock!=null)dock.setDragHidden(false);
        if(dockDragOverlay!=null)dockDragOverlay.clearImmediate();
                if(BuildConfig.DEBUG)getSharedPreferences("workspace",MODE_PRIVATE).edit().putString("parallel_drop_debug",parallelDropDebug+" END result="+event.getResult()).apply();
                syncParallelEdgeGesture();
                parallelDropSourceId=null;setParallelDropTarget(null);
                if(!drag.moved&&!event.getResult()){
                    setParallelControlsVisible(false);
                    if(source!=null)windowActions(source);else launcherActions(drag.component);
                }
                return true;
            default:
                return true;
        }
    }
    private void markParallelDragTravel(android.view.DragEvent event,StageDock.Drag drag){
        if(drag.moved)return;
        scene.getLocationOnScreen(controlLocation);
        float screenX=controlLocation[0]+event.getX(),screenY=controlLocation[1]+event.getY();
        if(!hitsControl(dock,screenX,screenY))drag.moved=true;
    }
    private String parallelDropCardAt(float x,float y){
        if(lastFrameNanos!=0||resizing)return null;
        scene.getLocationOnScreen(controlLocation);
        float screenX=controlLocation[0]+x,screenY=controlLocation[1]+y;
        if((!dock.isDragHidden()&&hitsControl(dock,screenX,screenY))||hitsControl(parallelTools,screenX,screenY))return null;
        if(parallelDropSourceId!=null&&parallelTiles.indexOf(parallelDropSourceId)<0&&parallelTiles.size()<ParallelSession.MAX_VISIBLE){
            ParallelEdgeDrop.Edge edge=ParallelEdgeDrop.at(x,y,scene.getWidth(),scene.getHeight(),getResources().getDisplayMetrics().density);
            if(edge!=null)return ParallelSession.insertionTarget(ParallelEdgeDrop.slot(edge,x,y,scene.getWidth(),scene.getHeight(),
                    parallelTiles.size()+1,presentation.parallelPairAxis()));
        }
        StageLayout.Bounds add=parallelDropAddBounds();
        if(add!=null&&x>=add.left&&x<add.right&&y>=add.top&&y<add.bottom)return ParallelSession.ADD_NEW;
        ParallelLayout geometry=parallelLayout(false);
        for(AppWindow w:windows){
            WorkspaceCard card=slots.card(w.id);int index=card==null?-1:parallelTiles.indexOf(card.id);
            if(index<0||w.closing)continue;
            StageLayout.Bounds tile=geometry.tile(index);
            if(x>=tile.left&&x<tile.right&&y>=tile.top&&y<tile.bottom)return card.id;
        }
        return null;
    }
    private StageLayout.Bounds parallelDropAddBounds(){
        if(parallelDropSourceId==null||parallelTiles.size()>=ParallelSession.MAX_VISIBLE||scene.getWidth()==0)return null;
        float width=dp(150),height=dp(44),bottom=Math.max(height,scene.getHeight()-(dock==null?0:dock.getHeight())-dp(12));
        float center=scene.getWidth()/2f;
        return new StageLayout.Bounds(center-width/2,bottom-height,center+width/2,bottom);
    }
    private String parallelDropLabelFor(String cardId){
        if(cardId==null||cardId.equals(parallelDropSourceId))return null;
        if(ParallelSession.isInsertionTarget(cardId))return "边缘分屏";
        if(ParallelSession.ADD_NEW.equals(cardId))return "添加新格";
        if(parallelTiles.indexOf(parallelDropSourceId)>=0)return "交换位置";
        for(AppWindow w:windows)if(slots.card(w.id).id.equals(cardId))return "替换 "+cardName(w);
        return "替换";
    }
    private void setParallelDropTarget(String cardId){
        parallelDropTarget=cardId;
        parallelDropLabel=parallelDropLabelFor(cardId);
        parallelInsertPreviewSlot=ParallelSession.isInsertionTarget(cardId)?ParallelSession.insertionSlot(cardId):
                parallelSelection!=null&&parallelSelection.drop()?parallelInsertPreviewSlot:-1;
        applyParallelResizePreview();
    }
    private void windowActions(AppWindow w){
        WorkbenchDialog d=new WorkbenchDialog(this,w.name,"窗口操作",320);
        d.row(WorkbenchIcon.Kind.APPS,"切换到窗口",null,false,false,()->select(w));
        d.row(WorkbenchIcon.Kind.PLUS,"新建此应用窗口",null,false,false,()->newInstance(w));
        boolean pinned=pinnedInDock(w.component);d.row(WorkbenchIcon.Kind.COLLECTION,pinned?"取消 Dock 固定":"固定到 Dock",null,false,false,()->pinApp(w.component,!pinned));
        if(slots.card(w.id).apps.size()>1)d.row(WorkbenchIcon.Kind.SPLIT,"移出分组，保留窗口",null,false,false,()->{slots.detach(w.id);groupChanged();});
        if(parallelMode()&&parallelTiles.size()==2&&parallelTile(w)>=0)
            d.row(WorkbenchIcon.Kind.SPLIT,"双窗排列",null,true,false,this::showParallelPairLayout);
        d.row(WorkbenchIcon.Kind.CLOSE,"关闭此窗口","仅移出这个应用，其他窗口保留",false,true,()->remove(w));showWorkbenchDialog(d);
    }
    private void loadParallelLayoutPrefs(){
        android.content.SharedPreferences prefs=getSharedPreferences("parallel_layout_prefs",MODE_PRIVATE);
        for(int count=2;count<=4;count++){
            ParallelLayout.Preset saved=ParallelLayout.Preset.byName(prefs.getString("layout_"+count,null),count);
            if(saved!=null)presentation.restoreParallelPreset(count,saved);
        }
    }
    private void showParallelPairLayout(){
        showParallelLayoutPicker(parallelMode()&&dock!=null&&dock.isShown()?dock.parallelLayoutAnchor():null);
    }
    private void showParallelLayoutPicker(View anchor){
        int count=parallelTiles.size();
        if(!parallelMode()||count<2||count>4)return;
        ParallelLayout.Preset current=parallelLayout(false).preset();
        ParallelLayoutPicker.show(this,anchor,count,current,this::showWorkbenchDialog,preset->{
            if(!parallelMode()||parallelTiles.size()!=count)return;
            getSharedPreferences("parallel_layout_prefs",MODE_PRIVATE).edit().putString("layout_"+count,preset.name()).apply();
            if(count==2){
                presentation.setParallelPairAxis(preset==ParallelLayout.Preset.PAIR_TOP_BOTTOM
                        ?ParallelLayout.PAIR_STACKED:ParallelLayout.PAIR_SIDE_BY_SIDE);
            }
            if(!presentation.setParallelPreset(count,preset))return;
            setParallelControlsVisible(false);
            liveReflow=true;
            layoutDirty=true;
            relayout(true);
        });
    }
    private void newInstance(AppWindow w){
        try{ActivityInfo info=AppLaunchEntries.find(getPackageManager(),ComponentName.unflattenFromString(w.component));
            if(info==null){notice("暂时无法新建窗口");return;}
            if(!InstancePolicy.supports(info.launchMode)){notice("此应用限制单一任务，无法新建独立窗口");return;}
            AppWindow created=addTarget(new AppTarget(java.util.UUID.randomUUID().toString(),w.component,w.userId));
            if(created!=null)ensureWindowLoading(created,true);
        }catch(Exception error){notice("暂时无法新建窗口");}
    }
    private void toggleFreeform(){AppWindow w=primary();if(w==null)return;WorkspaceCard card=slots.card(w.id);if(card.apps.size()<2)return;slots.freeform(w.id,!card.effectiveFreeform());groupChanged();}
    private void arrangementPanel(){AppWindow current=primary();if(current==null)return;WorkspaceCard card=slots.card(current.id);if(card.apps.size()<2)return;
        showWorkbenchDialog(WindowArrangementPanel.create(this,card.effectiveFreeform(),new WindowArrangementPanel.Actions(){
            public void split(){editGroup();}
            public void freeform(){toggleFreeform();}
            public void tile(){arrangeGroup(false);}public void cascade(){arrangeGroup(true);}
        }));
    }
    private void arrangeGroup(boolean cascade){AppWindow current=primary();if(current==null)return;List<AppWindow> members=cardMembers(current);
        if(members.size()<2)return;
        if(members.size()>36&&!cascade){notice("请先将此组拆分后平铺");return;}
        slots.freeform(current.id,true);for(int i=0;i<members.size();i++)slots.place(members.get(i).id,cascade?WindowPlacement.initial(i,members.size()):cn.paperfly.workbench.model.WindowArrangements.tile(i,members.size(),scene.getWidth()>scene.getHeight()));groupChanged();
    }
    private Drawable loadAppIcon(ActivityInfo info){
        try{return info.loadIcon(getPackageManager());}
        catch(RuntimeException unavailable){return null;}
    }
    private void flushPendingPackageChanges(){
        if(ending||paused||stopped)return;
        if(!pendingFullPackageRefresh&&pendingPackageChanges.isEmpty())return;
        boolean full=pendingFullPackageRefresh;
        List<String> batch=new ArrayList<>(pendingPackageChanges);
        pendingFullPackageRefresh=false;
        pendingPackageChanges.clear();
        if(full){
            dockCatalog.invalidate();
            loadDockRecents();
            refreshDock();
        }
        for(String pkg:batch)applyPackageChanged(pkg,!full);
    }
    private void packageChanged(String packageName){
        if(ending)return;
        if(paused||stopped){
            metadataReader.invalidate(packageName);
            if(packageName==null||packageName.isEmpty()||pendingPackageChanges.size()>=32){
                pendingFullPackageRefresh=true;
            }else{
                pendingPackageChanges.add(packageName);
            }
            return;
        }
        applyPackageChanged(packageName,true);
    }
    private void applyPackageChanged(String packageName,boolean refreshDockCatalog){
        if(ending)return;metadataReader.invalidate(packageName);
        if(refreshDockCatalog){dockCatalog.invalidatePackage(packageName);loadDockRecents();refreshDock();}
        PackageManager packages=getPackageManager();
        for(AppWindow w:new ArrayList<>(windows))if(w.packageName.equals(packageName)){int generation=++w.metadataGeneration;icons.execute(()->{
            ActivityInfo info=AppLaunchEntries.find(packages,ComponentName.unflattenFromString(w.component));
            AppCapabilitySignals refreshedSignals=metadataReader.read(w.component,w.userId);
            boolean readyToRetry=info!=null||w.userId!=0;
            String label=info==null?packageName+" · 暂不可用":AppLaunchEntries.label(packages,info);
            String title=label+(w.userId!=0?" · 分身":"")+(w.additionalInstance?" · 新窗口":"");
            Drawable loadedIcon=info==null?null:loadAppIcon(info);
            main.post(()->{if(ending||w.removed||generation!=w.metadataGeneration)return;w.available=readyToRetry;w.capabilitySignals=refreshedSignals;w.name=title;w.chrome.name(title);w.cover.name(title);w.setContentDescription("应用窗口："+title);namingDefinition=null;
                if(loadedIcon!=null){w.badge.icon.setImageDrawable(loadedIcon);w.cover.icon(loadedIcon);}
                if(!readyToRetry){w.cancelTouch();if(w.load!=null)loads.cancel(w.load,SystemClock.uptimeMillis());w.failed=true;w.ready=false;w.cover.showStatus("应用暂不可用 · 配置已保留");}
                else if(w.failed){
                    if(shouldAutoLoad(w))retryWindow(w,slots.primaryCard(w.id));
                    else{w.failed=false;w.cover.showStatus(RailLazyLoadPolicy.waitingStatus(true,false));}
                }
                updateTitle();refreshDock();arrange(false);
            });
        });}
    }
    private void retryWindow(AppWindow w){retryWindow(w,true);}
    private void retryWindow(AppWindow w,boolean prioritize){
        if(ending||w.removed||w.activeSurface==null||w.retrying||!w.available)return;
        if(w.failed&&w.display>=0&&service!=null){w.retrying=true;IWorkbenchService remote=service;int display=w.display;
            worker.execute(()->{boolean closed=false;try{closed=!"会话已结束".equals(remote.closeLiveWindow(display,session));}catch(Exception ignored){}boolean completed=closed;
                main.post(()->{
                    w.retrying=false;
                    if(ending||w.removed)return;
                    if(!completed){w.cover.showStatus("连接中断 · 点按重试");return;}
                    w.display=-1;w.requested=false;w.frames=0;
                    if(w.canvasCommits.interactionDeferred()){
                        // This is a fresh producer. Open it at the current layout instead of
                        // applying a frame condition that belonged to the released display.
                        w.canvasRevision++;w.canvasCommits.clear();w.requestedCanvas=null;
                        w.cover.showStatus("正在接续");
                        resizeSurface(w,false,presentation.workspaceFullscreen());
                        finishSplitPreview();
                    }
                    enqueueRetry(w,prioritize);
                });});
        }else enqueueRetry(w,prioritize);
    }
    private void enqueueRetry(AppWindow w,boolean prioritize){if(w.activeSurface==null||ending||w.removed||!w.available)return;
        if(w.load!=null)loads.cancel(w.load,SystemClock.uptimeMillis());w.failed=false;w.launchAuthorized=true;
        w.cover.showStatus(RailLazyLoadPolicy.waitingStatus(true,true));
        w.load=new LoadRequest(w,w.activeSurface);loads.add(w.load);if(prioritize)loads.prioritize(w.load);scheduleLoads();
    }
    private void dragWindow(AppWindow w,MotionEvent e,boolean resize){
        int action=e.getActionMasked();if(ending||resizing||!slots.primaryCard(w.id))return;
        if(action==MotionEvent.ACTION_DOWN){if(!slots.card(w.id).effectiveFreeform())return;select(w);w.cancelTouch();movingWindow=w;dragOriginal=slots.card(w.id).placements.get(w.windowId);dragX=e.getRawX();dragY=e.getRawY();return;}
        if(movingWindow!=w||dragOriginal==null)return;
        if(action==MotionEvent.ACTION_MOVE){StageLayout.Bounds area=target(0);float dx=(e.getRawX()-dragX)/area.width(),dy=(e.getRawY()-dragY)/area.height();
            slots.place(w.id,resize?WindowPlacement.bounded(dragOriginal.x,dragOriginal.y,dragOriginal.width+dx,dragOriginal.height+dy):WindowPlacement.bounded(dragOriginal.x+dx,dragOriginal.y+dy,dragOriginal.width,dragOriginal.height));
            StageLayout.Bounds to=windowTarget(w);w.x.snap(to.left);w.y.snap(to.top);w.width.snap(to.width());w.height.snap(to.height());applyFrame();}
        if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){
            if(action==MotionEvent.ACTION_CANCEL)slots.place(w.id,dragOriginal);
            else if(!resize){int[] origin=new int[2];scene.getLocationOnScreen(origin);float x=e.getRawX()-origin[0],y=e.getRawY()-origin[1];
                if(!railHidden()&&(style.railRight?x>scene.getWidth()-railWidth():x<railWidth())){
                    AppWindow destination=null;for(AppWindow candidate:windows)if(!slots.primaryCard(candidate.id)){StageLayout.Bounds b=target(slots.slotOf(candidate.id));if(y>=b.top&&y<=b.bottom){destination=candidate;break;}}
                    if(destination!=null)slots.moveMember(w.id,destination.id);else slots.detach(w.id);layoutDirty=true;
                }}
            movingWindow=null;dragOriginal=null;if(resize||layoutDirty){layoutDirty=true;relayout(true);}arrange(true);changed();focusCurrent();
        }
    }
    private void cycleWindow(boolean reverse){
        if(windows.isEmpty())return;int index=Math.max(0,windows.indexOf(inputTarget()));int next=(index+(reverse?-1:1)+windows.size())%windows.size();select(windows.get(next),()->arrange(true));
    }
    private void showShortcuts(){
        ShortcutsPanel.show(this,touchGesturesEnabled,()->{touchGesturesEnabled=!touchGesturesEnabled;saveMenuPreferences();},this::showWorkbenchDialog);
    }
    @Override public boolean dispatchKeyEvent(KeyEvent e){
        if(keyboard.commandRelease(e))return true;
        if(activeDialog!=null&&activeDialog.isShowing()||externalPicker)return super.dispatchKeyEvent(e);
        int key=e.getKeyCode();
        if(dockPopover!=null&&dockPopover.isShowing()){
            if(key==KeyEvent.KEYCODE_ESCAPE&&e.getAction()==KeyEvent.ACTION_DOWN){
                keyboard.commandDown(e);dockPopover.dismiss();return true;
            }
            super.dispatchKeyEvent(e);return true;
        }
        if(dock!=null&&dock.hasFocus()&&(key==KeyEvent.KEYCODE_MENU||key==KeyEvent.KEYCODE_F10&&e.isShiftPressed())){
            return super.dispatchKeyEvent(e);
        }
        boolean command=e.isAltPressed()&&(e.getKeyCode()==KeyEvent.KEYCODE_TAB||e.isCtrlPressed()&&(e.getKeyCode()==KeyEvent.KEYCODE_D||e.getKeyCode()==KeyEvent.KEYCODE_R||e.getKeyCode()==KeyEvent.KEYCODE_N));
        if(command){if(e.getAction()==KeyEvent.ACTION_DOWN&&e.getRepeatCount()==0){keyboard.commandDown(e);keyboard.release(service,session);switch(e.getKeyCode()){
            case KeyEvent.KEYCODE_TAB:cycleWindow(e.isShiftPressed());break;
            case KeyEvent.KEYCODE_D:
                if(parallelMode())setParallelControlsVisible(!presentation.parallelControlsVisible());
                else updateOptions(draft.snapshot().options.visible(!draft.snapshot().options.dockVisible));
                break;
            case KeyEvent.KEYCODE_R:
                if(!parallelMode())setRailHidden(!railHidden());
                break;
            case KeyEvent.KEYCODE_N:pickApp();break;}}return true;}
        View focusedView=getCurrentFocus();
        if(parallelDividers!=null&&parallelDividers.handlesKey(focusedView,e.getKeyCode()))return super.dispatchKeyEvent(e);
        if(parallelMode()&&(focusedView==parallelTools||dock.hasFocus())
                &&(e.getKeyCode()==KeyEvent.KEYCODE_DPAD_CENTER||e.getKeyCode()==KeyEvent.KEYCODE_ENTER||e.getKeyCode()==KeyEvent.KEYCODE_SPACE))return super.dispatchKeyEvent(e);
        AppWindow w=inputTarget();if(w!=null&&w.ready&&!stageSurfaceBlocksInput(w)&&!railNeedsResume(w)&&InputPolicy.allowedKey(e.getKeyCode())&&service!=null){
            if(keyboard.forward(service,session,w.display,e))return true;
        }
        return super.dispatchKeyEvent(e);
    }
    private boolean genericMotion(AppWindow w,MotionEvent e){
        if(ending||!w.ready||w.removed||w.closing||w.inputResize!=null||w.fullscreenPreview!=null||stageSurfaceBlocksInput(w)||railNeedsResume(w)||service==null)return false;
        if(parallelMode()?parallelTile(w)<0:!slots.primaryCard(w.id))return false;
        try{service.liveTouch(w.display,e,session);return true;}catch(Exception error){return false;}
    }

    private void configurationFailed(String message){
        if(ending||isFinishing()||isDestroyed())return;
        Toast.makeText(this,message,Toast.LENGTH_LONG).show();leave();
    }
    private void applyLoadedMenuPreferences(MenuPreferences preferences){
        lastQueuedMenuPreferences=preferences;
        railActivity.setKeepActive(preferences.railKeepActive);
        railActivity.setInteractive(preferences.parallelMode);
        presentation.setParallelMode(preferences.parallelMode);
        presentation.setWorkspaceFullscreen(preferences.workspaceFullscreen);
        fullscreenMotion.snap(preferences.workspaceFullscreen);
        touchGesturesEnabled=preferences.touchGesturesEnabled;
        keepScreenOnEnabled=preferences.keepScreenOn;
        powerOverlayEnabled=preferences.powerOverlay;
        syncKeepScreenOn();
        syncPowerOverlay();
        schedulePower(true);
        configureFullscreenWindow();
        if(!windows.isEmpty())enqueueDeferredWindows();
        updateStageControls();
        refreshDock();
    }
    private void saveMenuPreferences(){
        if(draft==null)return;
        MenuPreferences snapshot=new MenuPreferences(
                railActivity.keepActive(),
                presentation.workspaceFullscreen(),
                parallelMode(),
                touchGesturesEnabled,
                keepScreenOnEnabled,
                powerOverlayEnabled);
        if(snapshot.equals(lastQueuedMenuPreferences))return;
        lastQueuedMenuPreferences=snapshot;
        persistence.setMenuPreferences(snapshot,library->{},this::saveMenuPreferencesFailed);
    }
    private void saveMenuPreferencesFailed(String message){
        lastQueuedMenuPreferences=null;
        saveFailed(message);
    }
    private void saveFailed(String message){
        lastQueuedDraft=null;
        if(ending||isFinishing()||isDestroyed()||saveErrorShown)return;
        saveErrorShown=true;Toast.makeText(this,message,Toast.LENGTH_LONG).show();
    }
    private int dp(float n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private TextView text(String value,int sp){TextView t=new TextView(this);t.setText(value);t.setTextSize(sp);t.setTextColor(Color.rgb(232,241,242));t.setGravity(Gravity.CENTER_VERTICAL);return t;}
}
