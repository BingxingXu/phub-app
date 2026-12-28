package com.mydeepdesign.phub

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.*
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import com.lynx.tasm.LynxViewBuilder
import dev.irisui.popups.IrisPopupHost
import kotlin.math.*

// No login, published app, external intent data or model path supplied by the caller.
class AvatarLab : ComponentActivity() {
    internal lateinit var layer:AvatarLayer
    internal lateinit var game:Sky
    private lateinit var board:FrameLayout
    private lateinit var stats:TextView
    private var page=0
    private var releasePage:()->Unit={}
    private val ink=Color.rgb(234,245,255)
    private val mint=Color.rgb(116,234,200)
    private fun dp(n:Int)=(n*resources.displayMetrics.density).roundToInt()
    private fun label(title:String,size:Int=14)=TextView(this).apply{
        text=title;textSize=size.toFloat();gravity=Gravity.CENTER;setTextColor(ink)
    }
    private fun row()=LinearLayout(this).apply{gravity=Gravity.CENTER;orientation=LinearLayout.HORIZONTAL}
    private fun LinearLayout.action(name:String,click:(TextView)->Unit):TextView{
        val button=label(name).apply{
            setTypeface(null,Typeface.BOLD)
            background=GradientDrawable().apply{setColor(Color.rgb(30,46,65));cornerRadius=dp(12).toFloat()}
            setOnClickListener{click(this)}
        }
        addView(button,LinearLayout.LayoutParams(0,dp(42),1f).apply{setMargins(dp(3),dp(3),dp(3),dp(3))})
        return button
    }
    override fun onCreate(state:Bundle?){
        super.onCreate(state)
        val root=LinearLayout(this).apply{
            orientation=LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(13,23,37))
            setPadding(dp(9),dp(8),dp(9),dp(8))
            setOnApplyWindowInsetsListener{v,i->
                v.setPadding(dp(9)+i.systemWindowInsetLeft,dp(8)+i.systemWindowInsetTop,dp(9)+i.systemWindowInsetRight,dp(8)+i.systemWindowInsetBottom)
                i
            }
        }
        val title=row()
        title.addView(label("星屑收集",19).apply{setTypeface(null,Typeface.BOLD);setTextColor(mint)},LinearLayout.LayoutParams(0,dp(42),1f))
        stats=label("正在加载…",13)
        title.addView(stats,LinearLayout.LayoutParams(0,dp(42),1.4f))
        root.addView(title)
        board=FrameLayout(this)
        root.addView(board,LinearLayout.LayoutParams(-1,0,1f))
        root.addView(row().apply{
            action("点头"){layer.player.nod=true}
            action("惊讶"){layer.player.expression=0}
            action("嫌弃"){layer.player.expression=1}
            action("奶酪"){layer.player.expression=2}
            action("还原"){layer.player.expression=-1;layer.reset()}
        })
        root.addView(row().apply{
            action("游戏"){show(0)}
            action("对话"){show(1)}
            action("Lynx"){show(2)}
            action("物理 ✓"){v->layer.player.apply{physics=!physics;v.text=if(physics)"物理 ✓" else "物理 ×"}}
            action("隐藏"){v->layer.player.apply{running=!running;visibility=if(running)View.VISIBLE else View.INVISIBLE;v.text=if(running)"隐藏" else "显示";stats.text=if(running)"正在加载…" else "已隐藏"}}
        })
        root.addView(label("Art & rig · Rhaps  ↗",12).apply{
            setTextColor(mint)
            setOnClickListener{startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                android.net.Uri.parse("https://rhapsperhaps.itch.io/free-slime-model")))}
        },LinearLayout.LayoutParams(-1,dp(28)))
        setContentView(root)
        show(state?.getInt("page")?:0)
    }
    private fun show(index:Int) {
        page=index
        releasePage()
        board.removeAllViews()
        releasePage={}
        val content=when(index){
            1->ComposeView(this).apply{
                val theme=HostTheme(this@AvatarLab)
                setBackgroundColor(theme.surface)
                setContent {
                    PhubTheme(theme){
                        IrisPopupHost{
                            ChatElementsTheme{
                                val messages=(1..16).map{n->if(n%2==1)
                                    HostChatMessage("user","第 ${n/2+1} 轮，准备好了吗？",n.toLong(),rowId=n.toLong())
                                else HostChatMessage("assistant","准备好啦！试着拖动我，或者双指调整大小。",n.toLong(),rowId=n.toLong())}
                                val transcript=TranscriptState(ThreadKey("test","home","guide"),"Guide","",
                                    messages,null,false,null,false,false)
                                Box(Modifier.fillMaxSize()){Transcript(transcript,{""},0,{}){}}
                            }
                        }
                    }
                }
            }
            2->LynxViewBuilder().build(this).apply{
                setBackgroundColor(Color.WHITE)
                renderTemplate(assets.open("example-miniapp/main.lynx.bundle").use{it.readBytes()},emptyMap<String,Any>())
                releasePage={destroy()}
            }
            else->Sky(this).also{game=it}
        }
        val viewport=GameViewport(this,content).apply { isMotionEventSplittingEnabled=false }
        board.addView(viewport)
        val oldPhysics=if(::layer.isInitialized)layer.player.physics else true
        val oldVisibility=if(::layer.isInitialized)layer.player.visibility else View.VISIBLE
        layer=AvatarLayer(this,"lab$index")
        layer.player.apply{
            physics=oldPhysics
            visibility=oldVisibility
            running=visibility==View.VISIBLE
            status={stats.text=it}
        }
        viewport.addView(layer,1,FrameLayout.LayoutParams(-1,-1))
        stats.text=if(oldVisibility==View.VISIBLE)"正在加载…" else "已隐藏"
        (findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout).let{
            ((it.getChildAt(0) as LinearLayout).getChildAt(0) as TextView).text=listOf("星屑收集","对话预览","小程序预览")[index]
        }
    }
    override fun onSaveInstanceState(out:Bundle){out.putInt("page",page);super.onSaveInstanceState(out)}
    override fun onResume(){super.onResume();layer.player.running=layer.player.visibility==View.VISIBLE}
    override fun onPause(){layer.player.running=false;super.onPause()}
    override fun onDestroy(){releasePage();super.onDestroy()}
}

// Deterministic moving targets keep the game rendering even if the player is idle.
internal class Sky(ctx:android.content.Context):View(ctx){
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val d=resources.displayMetrics.density
    var taps=0
    var score=0
    var frames=0
    private val stars=Array(9){PointF()}
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int){
        paint.shader=LinearGradient(0f,0f,0f,h.toFloat(),0xff182740.toInt(),0xff35478a.toInt(),Shader.TileMode.CLAMP)
    }
    override fun onDraw(canvas:Canvas){
        frames++
        val gradient=paint.shader
        paint.alpha=255
        canvas.drawPaint(paint)
        paint.shader=null
        val t=android.os.SystemClock.uptimeMillis()/1000.0
        for(i in 1..70){
            paint.color=Color.argb((95+80*sin(i+t)).toInt(),194,223,255)
            canvas.drawCircle(width*(i*37%97)/97f,height*(i*61%79)/79f,(i%3+1)*d*0.45f,paint)
        }
        stars.forEachIndexed{i,p->
            p.set(width*(0.12f+0.75f*((i*7)%9)/8)+sin(t+i).toFloat()*d*14,
                (height*0.73*((i*0.317+t*0.083)%1)+height*0.17).toFloat())
            paint.color=0x20ffd994
            canvas.drawCircle(p.x,p.y,17*d,paint)
            paint.color=0xffffdb89.toInt()
            paint.textAlign=Paint.Align.CENTER;paint.textSize=22*d
            canvas.drawText("★",p.x,p.y+8*d,paint)
        }
        paint.color=Color.WHITE;paint.textSize=18*d
        canvas.drawText("得分  $score    ·    触摸  $taps",width/2f,32*d,paint)
        paint.textSize=13*d
        canvas.drawText("点星星得分   /   拖动角色   /   双指缩放",width/2f,56*d,paint)
        paint.shader=gradient
        postInvalidateOnAnimation()
    }
    override fun onTouchEvent(e:MotionEvent):Boolean{
        if(e.actionMasked==MotionEvent.ACTION_DOWN){
            taps++
            if(stars.any{hypot(e.x-it.x,e.y-it.y)<24*d})score++
        }
        return true
    }
}
