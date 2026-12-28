package com.mydeepdesign.phub

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.*
import org.junit.Test

class AvatarLabTest {
    private fun control(v:View, name:String):Boolean{
        if(v is TextView && v.text.toString()==name)return v.performClick()
        return v is ViewGroup && (0 until v.childCount).any{control(v.getChildAt(it),name)}
    }

    @Test fun transparenceGestureAndLifecycle(){
        ActivityScenario.launch(AvatarLab::class.java).use { scenario ->
            fun awaitReady(){
                val deadline=SystemClock.uptimeMillis()+15000
                var ready=false
                do {
                    scenario.onActivity { a->
                        assertNull(a.layer.player.failure)
                        ready=a.layer.player.frames>8
                    }
                    if(!ready)SystemClock.sleep(100)
                }while(!ready && SystemClock.uptimeMillis()<deadline)
                assertTrue("no frames",ready)
            }
            fun click(s:String){ scenario.onActivity{assertTrue(control(it.window.decorView,s))} }
            click("游戏")
            awaitReady()
            scenario.onActivity{a->
                val layer=a.layer
                layer.reset()
                val p=layer.player
                assertTrue("view ${p.width} x ${p.height}", p.width>96 && p.height>144)
                val bmp=checkNotNull(p.getBitmap(96,144))
                var inside=-1
                var outside=-1
                var solid=0
                for(y in 0 until 144)for(x in 0 until 96){
                    val alpha=bmp.getPixel(x,y).ushr(24)
                    if(alpha>145){
                        solid++
                        if(x in 36..60 && y in 48..85 && inside<0)inside=y*96+x
                    }
                    if(alpha==0 && x in 3..12 && y in 4..12)outside=y*96+x
                }
                assertTrue("alpha coverage $solid",solid in 400..12500 && inside>=0 && outside>=0)
                val origin=IntArray(2)
                p.getLocationInWindow(origin)
                fun x(i:Int)=origin[0]+(i%96+0.5f)*p.width/96
                fun y(i:Int)=origin[1]+(i/96+0.5f)*p.height/144
                val now=SystemClock.uptimeMillis()
                fun event(kind:Int,i:Int,shift:Float=0f){
                    val ev=MotionEvent.obtain(now,now,kind,x(i)+shift,y(i),0)
                    a.dispatchTouchEvent(ev);ev.recycle()
                }
                val n=a.game.taps
                event(0,outside);event(1,outside)
                assertEquals("transparent tap",n+1,a.game.taps)
                val old=p.x
                event(0,inside);event(2,inside,-120f);event(1,inside,-120f)
                assertTrue("drag",old-p.x>60)
                assertEquals("drag leaked",n+1,a.game.taps)
                layer.reset()
                fun pinch(action:Int, distance:Float) {
                    val ids=Array(2){ i -> MotionEvent.PointerProperties().apply {
                        id=i
                        toolType=MotionEvent.TOOL_TYPE_FINGER
                    }}
                    val anchorX=x(inside)
                    val anchorY=y(inside)
                    val coords=Array(2){ i -> MotionEvent.PointerCoords().apply {
                        x=anchorX-i*distance
                        y=anchorY
                        pressure=1f
                        size=1f
                    }}
                    val ev=MotionEvent.obtain(now,SystemClock.uptimeMillis(),action,2,ids,coords,
                        0,0,1f,1f,0,0,android.view.InputDevice.SOURCE_TOUCHSCREEN,0)
                    a.dispatchTouchEvent(ev)
                    ev.recycle()
                }
                event(MotionEvent.ACTION_DOWN,inside)
                pinch(MotionEvent.ACTION_POINTER_DOWN or (1 shl 8),100f)
                pinch(MotionEvent.ACTION_MOVE,350f)
                pinch(MotionEvent.ACTION_MOVE,525f)
                pinch(MotionEvent.ACTION_POINTER_UP or (1 shl 8),525f)
                event(MotionEvent.ACTION_UP,inside)
                assertTrue("pinch scale ${p.scaleX}",p.scaleX>1.1f)
                assertEquals("pinch leaked",n+1,a.game.taps)
                layer.reset()
                p.nod=true
            }
            click("惊讶")
            SystemClock.sleep(1300)
            click("对话")
            awaitReady()
            click("Lynx")
            awaitReady()
            click("游戏")
            awaitReady()
            var frames=0
            click("隐藏")
            SystemClock.sleep(250)
            scenario.onActivity{frames=it.layer.player.frames}
            SystemClock.sleep(400)
            scenario.onActivity{assertEquals(frames,it.layer.player.frames)}
            click("显示")
            SystemClock.sleep(600)
            scenario.onActivity{assertTrue(it.layer.player.frames>frames)}
        }
    }
}
