package cn.paperfly.workbench;

import cn.paperfly.workbench.model.WorkspaceStyle;
import org.junit.Test;
import static org.junit.Assert.*;

public class StageLayoutTest {
    @Test public void independentPaneResizeKeepsItsTopAndBottomAnchored(){
        StageLayout.CardPose pose=new StageLayout.CardPose();
        for(float sx:new float[]{.25f,.5f,.8f,1f})for(float sy:new float[]{.3f,.7f,1f}){
            pose.set(400,120,sx,sy,2400,0,900);
            assertEquals(400,pose.translationX+pose.pivotX*(1-pose.scale),.001f);
            assertEquals(120,pose.translationY+pose.pivotY*(1-pose.scaleY),.001f);
            assertEquals(120+1600*sy,pose.translationY+pose.pivotY*(1-pose.scaleY)+1600*pose.scaleY,.001f);
        }
    }
    @Test public void independentResizeKeepsTheSharedPerspectiveHorizon(){
        StageLayout.CardPose pose=new StageLayout.CardPose();
        for(float yaw:new float[]{-StageLayout.SIDE_YAW,0,StageLayout.SIDE_YAW}){
            pose.set(120,400,.3f,.65f,1800,yaw,950);
            assertEquals(950,pose.translationY+pose.pivotY,.001f);
            pose.set(120,400,.3f,1800,yaw,950);
            assertEquals(pose.scale,pose.scaleY,0);
        }
    }
    @Test public void ordinaryDockBaselineFillsSplitAreaAndPreservesOnlyTheDividerGap(){
        for(boolean portrait:new boolean[]{false,true})for(int count:new int[]{2,3})for(float weight:new float[]{.3f,.5f,.6f}){
            StageLayout normal=scene(portrait,false,4);normal.dockInset=Math.round(StageLayout.DOCK_INSET_DP*2.25f);
            StageLayout.Bounds card=normal.target(0,0);boolean horizontal=!portrait;
            StageLayout.Bounds previous=null;
            for(int i=0;i<count;i++){
                StageLayout.Bounds pane=normal.member(card,i,count,weight,0);
                CanvasSize size=CanvasSize.pane(Math.round(pane.width()),Math.round(pane.height()),360);
                StageLayout.Bounds shown=StageLayout.fitCanvas(StageLayout.mapMember(card,card,pane),size.width,size.height);
                assertEquals(pane.left,shown.left,2);assertEquals(pane.right,shown.right,2);
                // Even-sized canvases can leave a few pixels at the long edge of a narrow pane.
                assertEquals(pane.top,shown.top,3);assertEquals(pane.bottom,shown.bottom,3);
                if(previous!=null)assertEquals(9,horizontal?shown.left-previous.right:shown.top-previous.bottom,3);
                previous=shown;
            }
        }
    }

    @Test public void sharedCardTransformKeepsPanesAdjacentAcrossPresentationAndSidebar(){
        for(boolean portrait:new boolean[]{false,true})for(int axis:new int[]{0,1,2}){
            StageLayout reference=scene(portrait,false,4);reference.dockInset=140;
            StageLayout.Bounds original=reference.target(0,0);
            for(StageLayout.Bounds target:new StageLayout.Bounds[]{scene(portrait,true,4).target(0,0),reference.target(1,0),new StageLayout.Bounds(0,0,2400,900)}){
                StageLayout.Bounds a=StageLayout.mapMember(target,original,reference.member(original,0,3,.5f,axis));
                StageLayout.Bounds b=StageLayout.mapMember(target,original,reference.member(original,1,3,.5f,axis));
                float scale=Math.min(target.width()/original.width(),target.height()/original.height());
                boolean horizontal=axis==1||axis==0&&!portrait;
                assertEquals(9*scale,horizontal?b.left-a.right:b.top-a.bottom,.001f);
                assertTrue(a.left>=target.left-.01f&&a.top>=target.top-.01f&&b.right<=target.right+.01f&&b.bottom<=target.bottom+.01f);
            }
        }
    }

    @Test public void workspaceFullscreenSplitMappingFillsEveryOuterEdge(){
        for(boolean portrait:new boolean[]{false,true})for(int axis:new int[]{0,1,2})for(int count:new int[]{2,3}){
            StageLayout reference=scene(portrait,false,4);reference.dockInset=140;
            StageLayout.Bounds original=reference.target(0,0),target=scene(portrait,true,4).target(0,0);
            float scaleX=target.width()/original.width(),scaleY=target.height()/original.height();
            float left=Float.POSITIVE_INFINITY,top=Float.POSITIVE_INFINITY,right=Float.NEGATIVE_INFINITY,bottom=Float.NEGATIVE_INFINITY;
            StageLayout.Bounds previous=null;boolean horizontal=axis==1||axis==0&&!portrait;
            for(int i=0;i<count;i++){
                StageLayout.Bounds mapped=StageLayout.mapMemberFill(target,original,reference.member(original,i,count,.6f,axis));
                left=Math.min(left,mapped.left);top=Math.min(top,mapped.top);right=Math.max(right,mapped.right);bottom=Math.max(bottom,mapped.bottom);
                if(previous!=null)assertEquals(9*(horizontal?scaleX:scaleY),horizontal?mapped.left-previous.right:mapped.top-previous.bottom,.001f);
                previous=mapped;
            }
            assertEquals(target.left,left,.001f);assertEquals(target.top,top,.001f);
            assertEquals(target.right,right,.001f);assertEquals(target.bottom,bottom,.001f);
        }
    }

    @Test public void dividerPointerMatchesMemberEdgeAndClampsBothOrientations(){
        StageLayout.Bounds card=new StageLayout.Bounds(100,200,1500,2100);
        for(boolean horizontal:new boolean[]{false,true})for(int count:new int[]{2,3,5})for(float weight:new float[]{.2f,.5f,.8f}){
            StageLayout.Bounds first=PaneLayout.member(card,0,count,weight,horizontal?1:2,8);
            assertEquals(weight,PaneLayout.weightAt(card,first.right+4,first.bottom+4,count,horizontal,8),.0001f);
            assertEquals(.2f,PaneLayout.weightAt(card,-100,-100,count,horizontal,8),0);
            assertEquals(.8f,PaneLayout.weightAt(card,4000,4000,count,horizontal,8),0);
        }
    }

    @Test public void nativeCanvasFitUsesOneToOnePixelsAndAnIntegerOrigin(){
        StageLayout.Bounds pane=new StageLayout.Bounds(495,20,3180,1839);
        StageLayout.Bounds shown=StageLayout.fitCanvasAtNativeScale(pane,2684,1818);
        assertEquals(496,shown.left,0);assertEquals(21,shown.top,0);
        assertEquals(3180,shown.right,0);assertEquals(1839,shown.bottom,0);
        assertEquals(2684,shown.width(),0);assertEquals(1818,shown.height(),0);
        assertEquals(shown.left%1,0,0);assertEquals(shown.top%1,0,0);
    }
    @Test public void nativeCanvasFitStillLetterboxesDifferentSizes(){
        StageLayout.Bounds pane=new StageLayout.Bounds(100,200,1100,1000);
        StageLayout.Bounds expected=StageLayout.fitCanvas(pane,2684,1818);
        StageLayout.Bounds shown=StageLayout.fitCanvasAtNativeScale(pane,2684,1818);
        assertEquals(expected.left,shown.left,0);assertEquals(expected.top,shown.top,0);
        assertEquals(expected.right,shown.right,0);assertEquals(expected.bottom,shown.bottom,0);
    }

    @Test public void nativeCanvasFitAlignsFractionalSplitWithoutResampling(){
        StageLayout.Bounds pane=new StageLayout.Bounds(495,20,1832.5f,1839);
        StageLayout.Bounds shown=StageLayout.fitCanvasAtNativeScale(pane,1336,1818);
        assertEquals(496,shown.left,0);assertEquals(21,shown.top,0);
        assertEquals(1832,shown.right,0);assertEquals(1839,shown.bottom,0);
        assertEquals(1336,shown.width(),0);assertEquals(1818,shown.height(),0);
    }

    private StageLayout scene(boolean portrait,boolean full,int count) {
        int w=portrait?1440:2304,h=portrait?2304:1440;
        int left=full?StageLayout.fullPrimaryLeft(w,h,2.25f,WorkspaceStyle.DEFAULT):0;
        CanvasSize canvas=CanvasSize.workspace(w,h,360,left);
        return new StageLayout(w,full?h:h-120,2.25f,full,count,WorkspaceStyle.DEFAULT);
    }

    @Test public void fullscreenReachesTopBottomRightAndPreservesRail() {
        for(boolean portrait:new boolean[]{false,true}) {
            StageLayout layout=scene(portrait,true,9);StageLayout.Bounds main=layout.target(0,0);
            assertEquals(layout.railWidth()+18,main.left,0);assertEquals(0,main.top,0);
            assertEquals(portrait?1440:2304,main.right,0);assertEquals(portrait?2304:1440,main.bottom,0);
        }
    }

    @Test public void onlyFullscreenRemovesTheOuterMarginOnEitherRailSide(){
        float density=2.625f,margin=21;
        WorkspaceStyle base=WorkspaceStyle.DEFAULT;
        for(int[] screen:new int[][]{{3200,2136},{2136,3200},{1080,2400}})
            for(boolean right:new boolean[]{false,true})for(boolean full:new boolean[]{false,true})
                for(int mode:new int[]{WorkspaceStyle.CARDS_DEFAULT,WorkspaceStyle.CARDS_COMPACT,WorkspaceStyle.CARDS_ICONS}){
                    WorkspaceStyle style=new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,
                            base.portraitRailDp,base.landscapeRailDp,base.maxRailFraction,right,mode,1f,"",0,true,false);
                    StageLayout layout=new StageLayout(screen[0],screen[1],density,full,5,style);
                    StageLayout.Bounds main=layout.target(0,0),canvas=layout.canvasTarget(0,0),side=layout.target(1,0);
                    float railEdge=full?Math.round(layout.railWidth()+margin):layout.railWidth()+margin;
                    for(StageLayout.Bounds bounds:new StageLayout.Bounds[]{main,canvas}){
                        assertEquals(full?0:margin,right?bounds.left:screen[0]-bounds.right,.001f);
                        assertEquals(railEdge,right?screen[0]-bounds.right:bounds.left,.001f);
                    }
                    assertTrue(side.width()>0&&side.height()>0);
                    assertTrue(right?side.left>=main.right:side.right<=main.left);
                }
    }

    @Test public void lastAddCardIsReachableWithZeroOneOrManyAppsInEitherMode() {
        for(boolean portrait:new boolean[]{false,true})for(boolean full:new boolean[]{false,true})for(int count:new int[]{0,1,9,24}) {
            StageLayout layout=scene(portrait,full,count);
            StageLayout.Bounds add=layout.target(Math.max(1,count),layout.clampOffset(Float.MAX_VALUE));
            assertTrue(add.top>=layout.railTop()-1);assertTrue(add.bottom<=layout.railBottom()+1);assertTrue(add.right>add.left);
            assertEquals(Math.max(1,count),layout.railEntries());
        }
    }

    @Test public void scrollChangesOnlySidePositionsNotPrimaryBounds() {
        StageLayout layout=scene(false,false,9);StageLayout.Bounds before=layout.target(0,0),after=layout.target(0,500);
        assertEquals(before.left,after.left,0);assertEquals(before.top,after.top,0);
        assertEquals(500,layout.target(1,0).top-layout.target(1,500).top,.001);
        assertEquals(0,layout.clampOffset(-20),0);
    }

    @Test public void styleChangesPlacementAndCanvasUsingTheSameRailPolicy() {
        WorkspaceStyle style=new WorkspaceStyle(0,0,0,90,150,.19f);
        int left=StageLayout.fullPrimaryLeft(2304,1440,2.25f,style);
        StageLayout layout=new StageLayout(2304,1440,2.25f,true,6,style);
        assertEquals(StageLayout.railWidthFor(2304,1440,2.25f,style)+18,left,0);assertEquals(left,layout.target(0,0).left,0);
        CanvasSize canvas=CanvasSize.workspace(2304,1440,360,left);
        assertEquals(1440,canvas.height*((2304d-left)/canvas.width),3);
    }

    @Test public void normalMainUsesFullHeightWithoutReservingTheRailControlsRow(){
        for(boolean portrait:new boolean[]{false,true}){
            StageLayout layout=scene(portrait,false,5);StageLayout.Bounds main=layout.target(0,0);
            assertEquals(18,main.top,0);
            assertEquals((portrait?2304:1440)-120-18,main.bottom,0);
            assertEquals(layout.railWidth()+18,main.left,0);
            assertEquals((portrait?1440:2304)-18,main.right,0);
            assertTrue(main.top<layout.railTop());
        }
    }

    @Test public void fourPreviewsFitAndFifthAddCardRemainsReachable(){
        for(boolean portrait:new boolean[]{false,true})for(boolean full:new boolean[]{false,true}){
            StageLayout layout=scene(portrait,full,5);float bottom=layout.railTop();
            for(int slot=1;slot<=4;slot++){
                StageLayout.Bounds card=layout.target(slot,0);
                assertTrue(card.top>=bottom);assertTrue(card.bottom<=layout.railBottom());
                assertTrue(card.width()>60);assertTrue(card.height()>60);bottom=card.bottom;
            }
            StageLayout.Bounds add=layout.target(5,layout.clampOffset(Float.MAX_VALUE));
            assertTrue(add.top>=layout.railTop());assertTrue(add.bottom<=layout.railBottom());
        }
    }

    @Test public void rightRailMirrorsGeometryWithoutCoveringMain(){
        WorkspaceStyle base=WorkspaceStyle.DEFAULT;
        WorkspaceStyle right=new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,112,190,.19f,true,false,1f,"",0,true);
        StageLayout left=new StageLayout(3040,1764,2.75f,false,5,base),mirrored=new StageLayout(3040,1764,2.75f,false,5,right);
        for(int slot=0;slot<=5;slot++){
            StageLayout.Bounds a=left.target(slot,0),b=mirrored.target(slot,0);
            assertEquals(3040-a.right,b.left,.001f);assertEquals(a.top,b.top,.001f);
        }
        assertTrue(mirrored.target(1,0).left>=mirrored.target(0,0).right-.001f);
    }

    @Test public void everyModeKeepsRailAndSideCardsDespiteAspectScaleAndSplitPreferences(){
        WorkspaceStyle base=WorkspaceStyle.DEFAULT;
        for(boolean portrait:new boolean[]{false,true})for(boolean right:new boolean[]{false,true})for(boolean full:new boolean[]{false,true}){
            WorkspaceStyle style=new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,112,190,.19f,right,true,.8f,"",1,true);
            int width=portrait?1440:2304,height=portrait?2304:1440;
            StageLayout layout=new StageLayout(width,height,2.25f,full,9,style);
            StageLayout.Bounds main=layout.target(0,0),side=layout.target(1,0);
            assertTrue(main.left>=0&&main.left<width);assertTrue(main.right>main.left&&main.right<=width);
            assertTrue(side.width()>0);assertTrue(side.height()>0);
            if(right)assertTrue(side.left>=main.right-.01f);else assertTrue(side.right<=main.left+.01f);
        }
    }

    @Test public void workspaceFullscreenIgnoresPrimaryScaleAndAspectRatio(){
        WorkspaceStyle base=WorkspaceStyle.DEFAULT;
        WorkspaceStyle style=new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,112,190,.19f,false,false,.8f,"",1,true);
        for(boolean portrait:new boolean[]{false,true}){
            int width=portrait?1440:2304,height=portrait?2304:1440;
            StageLayout layout=new StageLayout(width,height,2.25f,true,6,style);
            StageLayout.Bounds main=layout.target(0,0);
            assertEquals(StageLayout.fullPrimaryLeft(width,height,2.25f,style),main.left,0);
            assertEquals(0,main.top,0);assertEquals(width,main.right,0);assertEquals(height,main.bottom,0);
        }
    }

    @Test public void existingCanvasFitIsPreservedForNormalAndWorkspaceModes(){
        for(boolean portrait:new boolean[]{false,true})for(int members:new int[]{1,2,3}){
            int width=portrait?1440:2304,height=portrait?2304:1440;
            StageLayout normal=new StageLayout(width,height-120,2.25f,false,6,WorkspaceStyle.DEFAULT);
            StageLayout immersive=new StageLayout(width,height,2.25f,true,6,WorkspaceStyle.DEFAULT);
            for(int member=0;member<members;member++){
                StageLayout.Bounds normalPane=normal.member(normal.target(0,0),member,members,.6f,0);
                StageLayout.Bounds workspacePane=immersive.member(immersive.target(0,0),member,members,.6f,0);
                CanvasSize canvas=CanvasSize.pane(Math.round(normalPane.width()),Math.round(normalPane.height()),360);
                StageLayout.Bounds before=StageLayout.fitCanvas(normalPane,canvas.width,canvas.height);
                for(StageLayout.Bounds target:new StageLayout.Bounds[]{normalPane,workspacePane}){
                    StageLayout.Bounds shown=StageLayout.fitCanvas(target,canvas.width,canvas.height);
                    assertEquals(canvas.width/(float)canvas.height,shown.width()/shown.height(),.001f);
                    assertTrue(shown.left>=target.left-.01f);assertTrue(shown.top>=target.top-.01f);
                    assertTrue(shown.right<=target.right+.01f);assertTrue(shown.bottom<=target.bottom+.01f);
                    assertTrue(Math.abs(shown.width()-target.width())<.01f||Math.abs(shown.height()-target.height())<.01f);
                }
                StageLayout.Bounds after=StageLayout.fitCanvas(normalPane,canvas.width,canvas.height);
                assertEquals(before.left,after.left,0);assertEquals(before.top,after.top,0);
                assertEquals(before.right,after.right,0);assertEquals(before.bottom,after.bottom,0);
            }
        }
    }

    @Test public void displayScaleDoesNotChangeApplicationCanvasOrDensity(){
        WorkspaceStyle base=WorkspaceStyle.DEFAULT;
        for(boolean portrait:new boolean[]{false,true})for(boolean right:new boolean[]{false,true})for(float scale:new float[]{.6f,.8f,1f}){
            WorkspaceStyle style=new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,112,190,.19f,right,false,scale,"",0,true);
            int width=portrait?1440:2304,height=portrait?2304:1440;
            StageLayout layout=new StageLayout(width,height,2.25f,false,4,style);layout.dockInset=140;
            WorkspaceStyle fullStyle=new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,112,190,.19f,right,false,1f,"",0,true);
            StageLayout unscaled=new StageLayout(width,height,2.25f,false,4,fullStyle);unscaled.dockInset=140;
            StageLayout.Bounds canvas=layout.canvasTarget(0,0),expected=unscaled.canvasTarget(0,0),shown=layout.target(0,0);
            assertEquals(expected.left,canvas.left,0);assertEquals(expected.top,canvas.top,0);
            assertEquals(expected.right,canvas.right,0);assertEquals(expected.bottom,canvas.bottom,0);
            assertEquals(canvas.width()*scale,shown.width(),.001f);assertEquals(canvas.height()*scale,shown.height(),.001f);
            CanvasSize before=CanvasSize.paneWithin(Math.round(expected.width()),Math.round(expected.height()),360,Math.round(expected.width()),Math.round(expected.height()));
            CanvasSize after=CanvasSize.paneWithin(Math.round(canvas.width()),Math.round(canvas.height()),360,Math.round(canvas.width()),Math.round(canvas.height()));
            assertEquals(before.width,after.width);assertEquals(before.height,after.height);assertEquals(before.density,after.density);
        }
    }

    @Test public void threeCardModesKeepTheSameVisibleGapWithoutCompactDeadSpace(){
        for(boolean portrait:new boolean[]{false,true})for(boolean full:new boolean[]{false,true})for(int count:new int[]{2,5,9}){
            int width=portrait?1440:2304,height=portrait?2304:1440;
            StageLayout normal=new StageLayout(width,height,2.25f,full,count,cardMode(WorkspaceStyle.CARDS_DEFAULT));
            StageLayout compact=new StageLayout(width,height,2.25f,full,count,cardMode(WorkspaceStyle.CARDS_COMPACT));
            StageLayout icons=new StageLayout(width,height,2.25f,full,count,cardMode(WorkspaceStyle.CARDS_ICONS));
            for(StageLayout layout:new StageLayout[]{normal,compact,icons})for(float offset:new float[]{0,layout.clampOffset(Float.MAX_VALUE)}){
                for(int slot=1;slot<count;slot++){
                    StageLayout.Bounds current=layout.target(slot,offset),next=layout.target(slot+1,offset);
                    assertEquals(27,next.top-current.bottom,.001f);
                    assertEquals(layout.railGap(),layout.railItem()-current.height(),.001f);
                }
            }
            assertTrue(compact.target(1,0).height()<normal.target(1,0).height());
            assertEquals(normal.railWidth()*.82f,compact.railWidth(),.001f);
            assertTrue(compact.target(0,0).width()>normal.target(0,0).width());
            assertEquals(Math.min(normal.railWidth(),(56+(portrait?8:12))*2.25f),icons.railWidth(),.001f);
            assertTrue(icons.target(0,0).width()>compact.target(0,0).width());
            assertEquals(icons.target(1,0).width(),icons.target(1,0).height(),.001f);
            assertEquals(icons.target(1,0).height(),icons.railBadgeSize(),.001f);
        }
    }

    @Test public void phonePortraitUsesTopRailByDefaultWhileLandscapeAndTabletsKeepSideRail(){
        assertTrue(StageLayout.usesTopRail(1080,2400,2.625f,WorkspaceStyle.DEFAULT));
        assertTrue(StageLayout.usesTopRail(1280,2772,3.25f,WorkspaceStyle.DEFAULT));
        assertFalse(StageLayout.usesTopRail(2400,1080,2.625f,WorkspaceStyle.DEFAULT));
        assertFalse(StageLayout.usesTopRail(1440,2304,2.25f,WorkspaceStyle.DEFAULT));
        assertFalse(StageLayout.usesTopRail(2136,3200,2.75f,WorkspaceStyle.DEFAULT));
        WorkspaceStyle base=WorkspaceStyle.DEFAULT;
        WorkspaceStyle optOut=new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,
                base.portraitRailDp,base.landscapeRailDp,base.maxRailFraction,false,WorkspaceStyle.CARDS_DEFAULT,1f,"",0,true,false);
        assertFalse(StageLayout.usesTopRail(1080,2400,2.625f,optOut));
    }

    @Test public void phoneTopRailFillsWidthAndSupportsAllThreeCardModesAndFullscreen(){
        float density=2.625f,margin=Math.round(StageLayout.PRIMARY_HORIZONTAL_MARGIN_DP*density);
        WorkspaceStyle base=WorkspaceStyle.DEFAULT;
        for(boolean full:new boolean[]{false,true})for(boolean right:new boolean[]{false,true}){
            StageLayout normal=new StageLayout(1080,2400,density,full,6,new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,112,190,.19f,right,WorkspaceStyle.CARDS_DEFAULT,1f,"",0,true,true));
            StageLayout compact=new StageLayout(1080,2400,density,full,6,new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,112,190,.19f,right,WorkspaceStyle.CARDS_COMPACT,1f,"",0,true,true));
            StageLayout icons=new StageLayout(1080,2400,density,full,6,new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,112,190,.19f,right,WorkspaceStyle.CARDS_ICONS,1f,"",0,true,true));
            for(StageLayout layout:new StageLayout[]{normal,compact,icons}){
                assertTrue(layout.topRail());
                assertEquals(StageLayout.DOCK_INSET_DP+StageLayout.TOP_RAIL_DOCK_GAP_DP,layout.dockInsetDp(),.001f);
                StageLayout.Bounds main=layout.target(0,0);
                assertEquals(full?0:margin,main.left,.001f);
                assertEquals(full?1080:1080-margin,main.right,.001f);
                assertEquals(layout.railBottom()+Math.round(StageLayout.TOP_RAIL_HANDLE_GAP_DP*density),main.top,.001f);
                assertEquals(2400,main.bottom,.001f);
                for(float offset:new float[]{0,layout.clampOffset(Float.MAX_VALUE)}){
                    for(int slot=1;slot<6;slot++){
                        StageLayout.Bounds current=layout.target(slot,offset),next=layout.target(slot+1,offset);
                        assertEquals(layout.railTop(),current.top,.001f);
                        assertEquals(layout.railBottom(),current.bottom,.001f);
                        assertEquals(layout.railGap(),next.left-current.right,.001f);
                    }
                }
                StageLayout.Bounds add=layout.target(6,layout.clampOffset(Float.MAX_VALUE));
                assertTrue(add.left>=layout.railLeft()-1);
                assertTrue(add.right<=layout.railRight()+1);
            }
            assertTrue(compact.railHeight()<normal.railHeight());
            assertTrue(icons.railHeight()<compact.railHeight());
            assertEquals(icons.target(1,0).width(),icons.target(1,0).height(),.001f);
            assertEquals(icons.target(1,0).height(),icons.railBadgeSize(),.001f);
            assertTrue(compact.target(0,0).height()>normal.target(0,0).height());
            assertTrue(icons.target(0,0).height()>compact.target(0,0).height());
        }
    }

    @Test public void fullscreenKeepsRailCardSizeAndVisibleGapSoTrailingCardsMoveUp(){
        float density=2.25f;
        for(boolean portrait:new boolean[]{false,true})
            for(int mode:new int[]{WorkspaceStyle.CARDS_DEFAULT,WorkspaceStyle.CARDS_COMPACT}){
                WorkspaceStyle style=cardMode(mode);
                int width=portrait?1440:2304,fullHeight=portrait?2304:1440,normalHeight=fullHeight-120;
                StageLayout normal=new StageLayout(width,normalHeight,density,false,7,style);
                normal.dockInset=Math.round(StageLayout.DOCK_INSET_DP*density);
                StageLayout.Bounds normalPrimary=normal.canvasTarget(0,0);
                normal.railAspectRatio=normalPrimary.width()/normalPrimary.height();
                normal.railReferenceHeight=normal.railHeight();

                StageLayout full=new StageLayout(width,fullHeight,density,true,7,style);
                full.railAspectRatio=normalPrimary.width()/normalPrimary.height();
                full.railReferenceHeight=normal.railHeight();

                StageLayout.Bounds fullPrimary=full.canvasTarget(0,0);
                CanvasSize normalCanvas=CanvasSize.pane(Math.round(normalPrimary.width()),Math.round(normalPrimary.height()),360);
                CanvasSize fullCanvas=CanvasSize.pane(Math.round(fullPrimary.width()),Math.round(fullPrimary.height()),360);

                StageLayout.Bounds normalSlot1=normal.target(1,0),fullSlot1=full.target(1,0),fullSlot2=full.target(2,0);
                assertEquals(normalSlot1.width(),fullSlot1.width(),.001f);
                assertEquals(normalSlot1.height(),fullSlot1.height(),.001f);
                assertEquals(normal.railItem(),full.railItem(),.001f);
                assertTrue(full.railHeight()>normal.railHeight());
                assertTrue(fullSlot1.top<normalSlot1.top);
                assertTrue(full.target(5,0).top<normal.target(5,0).top);

                StageLayout.Bounds shownNormal1=StageLayout.fitCanvas(fullSlot1,normalCanvas.width,normalCanvas.height);
                StageLayout.Bounds shownNormal2=StageLayout.fitCanvas(fullSlot2,normalCanvas.width,normalCanvas.height);
                assertEquals(full.railGap(),shownNormal2.top-shownNormal1.bottom,1f);

                StageLayout.Bounds shownFromFull=StageLayout.fitCanvas(fullSlot1,fullCanvas.width,fullCanvas.height);
                assertEquals(fullSlot1.top,shownFromFull.top,.01f);
                assertEquals(fullSlot1.bottom,shownFromFull.bottom,.01f);
                assertEquals(full.railGap(),shownNormal2.top-shownFromFull.bottom,1f);
            }
    }

    @Test public void fullscreenFallbackRatioPreservesNormalRailGapWithoutExternalReference(){
        float density=2.25f;
        for(boolean portrait:new boolean[]{false,true}){
            int width=portrait?1440:2304,height=portrait?2304:1440;
            StageLayout normal=new StageLayout(width,height,density,false,6,WorkspaceStyle.DEFAULT);
            normal.dockInset=Math.round(StageLayout.DOCK_INSET_DP*density);
            StageLayout full=new StageLayout(width,height,density,true,6,WorkspaceStyle.DEFAULT);
            StageLayout.Bounds normalCard=normal.target(1,0),fullCard=full.target(1,0);
            assertEquals(normalCard.width(),fullCard.width(),.001f);
            assertEquals(normalCard.height(),fullCard.height(),.001f);
        }
    }

    @Test public void phoneLandscapeUsesFullSafeVerticalHeightAndKeepsDockGapWhenShown(){
        float density=3.25f;
        int width=2657,height=1125;
        int hMargin=Math.round(StageLayout.PRIMARY_HORIZONTAL_MARGIN_DP*density);
        WorkspaceStyle base=WorkspaceStyle.DEFAULT;
        for(boolean right:new boolean[]{false,true})for(int mode:new int[]{WorkspaceStyle.CARDS_DEFAULT,WorkspaceStyle.CARDS_COMPACT,WorkspaceStyle.CARDS_ICONS}){
            WorkspaceStyle style=new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,
                    base.portraitRailDp,base.landscapeRailDp,base.maxRailFraction,right,mode,1f,"",0,true,true);
            StageLayout normal=new StageLayout(width,height,density,false,5,style);
            assertTrue(normal.phoneLandscape());
            assertFalse(normal.topRail());
            assertEquals(StageLayout.DOCK_INSET_DP+StageLayout.TOP_RAIL_DOCK_GAP_DP,normal.dockInsetDp(),.001f);
            assertEquals(Math.round(48*density),normal.railTop(),.001f);
            assertEquals(height,normal.railBottom(),.001f);

            StageLayout.Bounds hiddenDockMain=normal.target(0,0);
            assertEquals(0,hiddenDockMain.top,.001f);
            assertEquals(height,hiddenDockMain.bottom,.001f);
            assertEquals(hMargin,right?hiddenDockMain.left:width-hiddenDockMain.right,.001f);
            assertEquals(normal.railWidth()+hMargin,right?width-hiddenDockMain.right:hiddenDockMain.left,.001f);

            normal.dockInset=Math.round(normal.dockInsetDp()*density);
            StageLayout.Bounds shownDockMain=normal.target(0,0);
            assertEquals(0,shownDockMain.top,.001f);
            assertEquals(height-normal.dockInset,shownDockMain.bottom,.001f);
            assertEquals(Math.round(StageLayout.TOP_RAIL_DOCK_GAP_DP*density),
                    (height-Math.round(StageLayout.DOCK_INSET_DP*density))-shownDockMain.bottom,1f);

            StageLayout.Bounds add=normal.target(5,normal.clampOffset(Float.MAX_VALUE));
            assertTrue(add.top>=normal.railTop()-1);
            assertTrue(add.bottom<=normal.railBottom()+1);

            StageLayout full=new StageLayout(width,height,density,true,5,style);
            StageLayout.Bounds fullMain=full.target(0,0);
            assertEquals(0,fullMain.top,.001f);
            assertEquals(height,fullMain.bottom,.001f);
            assertEquals(Math.round(8*density),full.railTop(),.001f);
            assertEquals(height-Math.round(56*density),full.railBottom(),.001f);
        }
    }

    @Test public void reservesDockCanvasExpandsPhoneLandscapeAndHiddenDockWithoutBreakingTabletAutoHide(){
        StageLayout phonePortrait=new StageLayout(1080,2400,2.625f,false,5,WorkspaceStyle.DEFAULT);
        assertTrue(phonePortrait.topRail());
        assertFalse(phonePortrait.phoneLandscape());
        assertTrue(phonePortrait.reservesDockCanvas(true,false));
        assertFalse(phonePortrait.reservesDockCanvas(true,true));
        assertFalse(phonePortrait.reservesDockCanvas(false,false));

        StageLayout phoneLandscape=new StageLayout(2400,1080,2.625f,false,5,WorkspaceStyle.DEFAULT);
        assertFalse(phoneLandscape.topRail());
        assertTrue(phoneLandscape.phoneLandscape());
        assertTrue(phoneLandscape.reservesDockCanvas(true,false));
        assertFalse(phoneLandscape.reservesDockCanvas(true,true));
        assertFalse(phoneLandscape.reservesDockCanvas(false,false));

        StageLayout phoneLandscapeFull=new StageLayout(2400,1080,2.625f,true,5,WorkspaceStyle.DEFAULT);
        assertFalse(phoneLandscapeFull.reservesDockCanvas(true,false));

        StageLayout tabletLandscape=scene(false,false,5);
        assertFalse(tabletLandscape.topRail());
        assertFalse(tabletLandscape.phoneLandscape());
        assertEquals(StageLayout.DOCK_INSET_DP,tabletLandscape.dockInsetDp(),.001f);
        assertTrue(tabletLandscape.reservesDockCanvas(true,false));
        assertTrue(tabletLandscape.reservesDockCanvas(true,true));
        assertFalse(tabletLandscape.reservesDockCanvas(false,false));
    }

    @Test public void phoneLandscapeCapsInflatedStatusBarInsetWithoutCoveringTopCutout(){
        float density=3.25f;
        int cap=Math.round(StageLayout.PHONE_LANDSCAPE_MAX_STATUS_BAR_DP*density);
        // HyperOS-like landscape: cutout rotated to left (cutoutTop=0), statusBars inflated to 152px (~46.8dp).
        assertEquals(cap,StageLayout.sceneTopInset(2772,1280,density,152,0));
        // Standard Android landscape status bar (24dp = 78px) stays untouched.
        assertEquals(78,StageLayout.sceneTopInset(2772,1280,density,78,0));
        // A real top cutout taller than the cap is never encroached.
        assertEquals(140,StageLayout.sceneTopInset(2772,1280,density,152,140));
        // Phone portrait and tablets keep their reported top inset untouched.
        assertEquals(152,StageLayout.sceneTopInset(1280,2772,density,152,152));
        assertEquals(152,StageLayout.sceneTopInset(1280,2772,density,152,0));
        assertEquals(108,StageLayout.sceneTopInset(2304,1440,2.25f,108,0));
    }

    @Test public void hiddenRailExpandsPrimaryToFullWidthInNormalAndFullscreen(){
        float density=2.625f;
        int margin=Math.round(StageLayout.PRIMARY_HORIZONTAL_MARGIN_DP*density);
        WorkspaceStyle base=WorkspaceStyle.DEFAULT;
        for(int[] screen:new int[][]{{3392,2400},{2400,3392},{1080,2400},{2400,1080}})
            for(boolean right:new boolean[]{false,true})
                for(int mode:new int[]{WorkspaceStyle.CARDS_DEFAULT,WorkspaceStyle.CARDS_COMPACT,WorkspaceStyle.CARDS_ICONS})
                    for(boolean full:new boolean[]{false,true}){
                        WorkspaceStyle hidden=new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,
                                base.portraitRailDp,base.landscapeRailDp,base.maxRailFraction,right,mode,1f,"",0,true,true,true);
                        StageLayout layout=new StageLayout(screen[0],screen[1],density,full,5,hidden);
                        assertTrue(layout.railHidden());
                        assertFalse(layout.topRail());
                        assertEquals(0f,layout.railWidth(),0f);
                        assertEquals(0,StageLayout.fullPrimaryLeft(screen[0],screen[1],density,hidden));
                        StageLayout.Bounds main=layout.target(0,0);
                        assertEquals(full?0f:margin,main.left,.001f);
                        assertEquals(full?screen[0]:screen[0]-margin,main.right,.001f);
                        if(full){
                            assertEquals(0f,main.top,.001f);
                            assertEquals(screen[1],main.bottom,.001f);
                        }
                        StageLayout.Bounds side=layout.target(1,0);
                        assertTrue(side.width()>0&&side.height()>0);
                        assertTrue(right?side.left>=screen[0]-.01f:side.right<=.01f);
                    }
        StageLayout hiddenPhonePortrait=new StageLayout(1080,2400,2.625f,false,5,base.withRailHidden(true));
        assertFalse(hiddenPhonePortrait.reservesDockCanvas(true,true));
        assertTrue(hiddenPhonePortrait.reservesDockCanvas(true,false));
        StageLayout hiddenTablet=new StageLayout(3392,2400,2.625f,false,5,base.withRailHidden(true));
        assertTrue(hiddenTablet.reservesDockCanvas(true,true));
        assertFalse(hiddenTablet.reservesDockCanvas(false,false));
    }

    @Test public void phoneLandscapeCapsRailCardAspectRatioAndClampsChrome(){
        float density=2.75f;
        // OPPO Find N3 outer screen (2484x1116) after landscape cutout & status bar inset (~2352x1020).
        int width=2352,height=1020;
        WorkspaceStyle base=WorkspaceStyle.DEFAULT;
        for(int railDp:new int[]{70,85,120,190})
            for(int mode:new int[]{WorkspaceStyle.CARDS_DEFAULT,WorkspaceStyle.CARDS_COMPACT}){
                WorkspaceStyle style=new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,
                        Math.max(70,Math.round(railDp*.59f)),railDp,railDp==190?base.maxRailFraction:.35f,
                        false,mode,1f,"",0,true,true);
                StageLayout normal=new StageLayout(width,height,density,false,3,style);
                normal.dockInset=Math.round(normal.dockInsetDp()*density);
                StageLayout.Bounds primary=normal.canvasTarget(0,0);
                float primaryRatio=primary.width()/primary.height();
                assertTrue("Expected ultra-wide phone landscape primary ratio > 2.0",primaryRatio>2f);
                normal.railAspectRatio=primaryRatio;
                normal.railReferenceHeight=normal.railHeight();

                StageLayout.Bounds side=normal.target(1,0);
                StageLayout.Bounds add=normal.target(3,0);
                assertEquals(StageLayout.PHONE_LANDSCAPE_RAIL_MAX_ASPECT_RATIO,side.width()/side.height(),.01f);
                assertTrue("Narrow rail card height must not collapse below 28dp",side.height()>=28f*density);
                assertEquals(normal.railGap(),normal.target(2,0).top-side.bottom,.01f);

                int badgeSize=StageLayout.railPreviewBadgeSize(normal.railBadgeSize(),density,false);
                assertTrue("Preview badge must fit inside rail card height",badgeSize<side.height());
                assertTrue(badgeSize<=Math.round(30f*density));

                int addW=Math.round(add.width()),addH=Math.round(add.height());
                int addBadge=StageLayout.addCardBadgeSizePx(addW,addH,density);
                float addCorner=StageLayout.addCardCornerRadiusPx(addW,addH,density);
                assertTrue("Add badge circle must fit cleanly inside addCard",addBadge<addH);
                assertTrue("Add card corner must not collapse into a capsule",addCorner<=addH*.3f);

                assertTrue(StageLayout.needsCoverCrop(side.width(),side.height(),Math.round(primary.width()),Math.round(primary.height())));
                StageLayout.CoverCrop landCrop=StageLayout.coverCrop(side.width(),side.height(),Math.round(primary.width()),Math.round(primary.height()));
                assertFalse(landCrop.isIdentity());
                assertTrue(landCrop.scaleX>=1f&&landCrop.scaleX<=StageLayout.MAX_HORIZONTAL_COVER_CROP+.001f);

                StageLayout.CoverCrop portCrop=StageLayout.coverCrop(side.width(),side.height(),1080,2200);
                assertFalse(portCrop.isIdentity());
                assertEquals(1f,portCrop.scaleX,.001f);
                assertEquals(0f,portCrop.translateY,.001f);

                // Fullscreen preserves the capped aspect ratio, visible gap, and fits within the fullscreen rail.
                StageLayout full=new StageLayout(width,height,density,true,3,style);
                full.railAspectRatio=primaryRatio;
                full.railReferenceHeight=normal.railHeight();
                StageLayout.Bounds fullSide=full.target(1,0);
                assertEquals(StageLayout.PHONE_LANDSCAPE_RAIL_MAX_ASPECT_RATIO,fullSide.width()/fullSide.height(),.01f);
                assertTrue(fullSide.height()<=side.height()+.01f);
                assertTrue(fullSide.height()>=28f*density);
                if(railDp<=120){
                    assertEquals(side.width(),fullSide.width(),.01f);
                    assertEquals(side.height(),fullSide.height(),.01f);
                }
                assertEquals(full.railGap(),full.target(2,0).top-fullSide.bottom,.01f);
                StageLayout.Bounds fullAdd=full.target(3,full.clampOffset(Float.MAX_VALUE));
                assertTrue(fullAdd.top>=full.railTop()-1&&fullAdd.bottom<=full.railBottom()+1);
            }
    }

    @Test public void tabletRailPreservesNativePrimaryRatioAndDefaultChromeSizes(){
        float density=2.25f;
        for(int[] screen:new int[][]{{2304,1320},{1440,2184},{3200,2016}})
            for(int mode:new int[]{WorkspaceStyle.CARDS_DEFAULT,WorkspaceStyle.CARDS_COMPACT}){
                StageLayout layout=new StageLayout(screen[0],screen[1],density,false,5,cardMode(mode));
                layout.dockInset=Math.round(StageLayout.DOCK_INSET_DP*density);
                StageLayout.Bounds primary=layout.canvasTarget(0,0);
                float primaryRatio=primary.width()/primary.height();
                layout.railAspectRatio=primaryRatio;
                layout.railReferenceHeight=layout.railHeight();

                StageLayout.Bounds side=layout.target(1,0);
                assertEquals(primaryRatio,side.width()/side.height(),.001f);
                assertEquals(Math.round(30f*density),StageLayout.railPreviewBadgeSize(layout.railBadgeSize(),density,false));
                assertEquals(Math.round(38f*density),StageLayout.addCardBadgeSizePx(Math.round(side.width()),Math.round(side.height()),density));
                assertEquals(Math.round(18f*density),StageLayout.addCardCornerRadiusPx(Math.round(side.width()),Math.round(side.height()),density),.01f);
            }
    }

    @Test public void phoneTopRailStaysCompactTallPhoneDoesNotSaturateHeight(){
        float density=2.625f;
        WorkspaceStyle base=WorkspaceStyle.DEFAULT;
        WorkspaceStyle top=new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,
                112,190,.19f,false,WorkspaceStyle.CARDS_DEFAULT,1f,"",0,true,true);
        StageLayout normalPhone=new StageLayout(1080,2400,density,false,6,top);
        StageLayout tallPhone=new StageLayout(1080,3200,density,false,6,top);
        // Fork: top rail is capped at 80dp so wide-and-short phone screens keep the app usable.
        assertTrue(normalPhone.railHeight()<=Math.round(80*density));
        assertEquals(normalPhone.railHeight(),tallPhone.railHeight(),0);
        assertTrue(normalPhone.railHeight()<Math.round(116*density));
        // Primary card starts right below the shortened rail and handle gap.
        assertEquals(normalPhone.railBottom()+Math.round(StageLayout.TOP_RAIL_HANDLE_GAP_DP*density),
                normalPhone.target(0,0).top,.001f);
    }

    @Test public void revealPillStripIsReservedOnlyForAutoHidePhoneLayouts(){
        WorkspaceStyle base=WorkspaceStyle.DEFAULT;
        WorkspaceStyle top=new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,
                112,190,.19f,false,WorkspaceStyle.CARDS_DEFAULT,1f,"",0,true,true);
        StageLayout phonePortrait=new StageLayout(1080,2400,2.625f,false,5,top);
        assertTrue(phonePortrait.reservesRevealPillStrip(true,true));
        assertFalse(phonePortrait.reservesRevealPillStrip(true,false));
        assertFalse(phonePortrait.reservesRevealPillStrip(false,true));
        assertFalse(new StageLayout(1080,2400,2.625f,true,5,top).reservesRevealPillStrip(true,true));
        // Auto-hide layouts must NOT reserve the full dock canvas: the reveal strip is display-only.
        assertFalse(phonePortrait.reservesDockCanvas(true,true));
        assertTrue(phonePortrait.reservesDockCanvas(true,false));
    }

    private WorkspaceStyle cardMode(int mode){
        WorkspaceStyle base=WorkspaceStyle.DEFAULT;
        return new WorkspaceStyle(base.backgroundStart,base.backgroundMiddle,base.backgroundEnd,112,190,.19f,false,mode,1f,"",0,true);
    }
}
