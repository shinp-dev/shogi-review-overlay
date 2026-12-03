package com.shinpstudio.shogireviewoverlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.min

/** Three independently adjustable rectangles, saved per review target. */
class BoardCalibrationView(context: Context, private val onDone: () -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private val boxes = Array(3) { RectF() }
    private val names = arrayOf("上持ち駒", "盤面", "下持ち駒")
    private var selected = 1
    private var dragging = false
    private var resizing = false
    private var lastX = 0f
    private var lastY = 0f
    private var initialized = false
    private fun dp(x: Float) = x * density
    override fun onSizeChanged(w: Int,h: Int,oldw: Int,oldh: Int) {
        super.onSizeChanged(w,h,oldw,oldh)
        if (w<=0 || h<=0) return
        boxes[0] = OverlaySettings.handFrame(context,true).pixels(w,h)
        boxes[1] = OverlaySettings.board(context).pixels(w,h)
        boxes[2] = OverlaySettings.handFrame(context,false).pixels(w,h)
        initialized = true
    }
    private fun button(index: Int): RectF {
        val start = dp(6f)
        val step = (width-2*start)/4f
        return RectF(start+step*index,dp(48f),start+step*(index+1)-dp(3f),dp(91f))
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!initialized) return
        for(i in boxes.indices) {
            val box=boxes[i]
            paint.style=Paint.Style.FILL
            paint.color=if(i==selected) 0x2540E080 else 0x1240E080
            canvas.drawRect(box,paint)
            paint.style=Paint.Style.STROKE
            paint.strokeWidth=dp(if(i==selected) 2.8f else 1.5f)
            paint.color=0xFF40E080.toInt()
            canvas.drawRect(box,paint)
            if(i==1){
                paint.strokeWidth=dp(.8f); paint.color=0xAAFFFFFF.toInt()
                for(n in 1..8){val x=box.left+box.width()*n/9f;val y=box.top+box.height()*n/9f;canvas.drawLine(x,box.top,x,box.bottom,paint);canvas.drawLine(box.left,y,box.right,y,paint)}
            }
            paint.style=Paint.Style.FILL
            if(i==selected){paint.color=0xFF137365.toInt();canvas.drawCircle(box.right,box.bottom,dp(13f),paint)}
            paint.typeface=Typeface.DEFAULT_BOLD;paint.textSize=dp(11f)
            val tx=box.left+dp(3f);val ty=(box.top-dp(3f)).coerceAtLeast(dp(12f))
            paint.color=0xE51F2630.toInt();canvas.drawRect(tx-dp(2f),ty-paint.textSize,tx+paint.measureText(names[i])+dp(2f),ty+dp(2f),paint)
            paint.color=Color.WHITE;canvas.drawText(names[i],tx,ty,paint)
        }
        for(i in 0..3){val b=button(i);paint.style=Paint.Style.FILL;paint.color=if(i==selected || i==3)0xF511835B.toInt()else 0xED1C2430.toInt();canvas.drawRoundRect(b,dp(7f),dp(7f),paint);paint.color=Color.WHITE;paint.textSize=min(dp(13f),b.width()/5f);paint.typeface=Typeface.DEFAULT_BOLD;val label=if(i==3)"完了" else names[i];canvas.drawText(label,b.centerX()-paint.measureText(label)/2,b.centerY()+paint.textSize/3,paint)}
    }
    private fun save(){
        if(!initialized)return
        OverlaySettings.saveBoard(context,BoardRect.fromPixels(boxes[1],width,height))
        OverlaySettings.saveHandFrames(context,BoardRect.fromPixels(boxes[0],width,height),BoardRect.fromPixels(boxes[2],width,height))
    }
    fun finish(){save();onDone()}
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if(!initialized)return true
        when(event.actionMasked){
            MotionEvent.ACTION_DOWN->{
                for(i in 0..3)if(button(i).contains(event.x,event.y)){dragging=false;if(i==3)post{finish()}else{selected=i;invalidate()};return true}
                val active=boxes[selected]
                val onHandle=abs(event.x-active.right)<=dp(23f)&&abs(event.y-active.bottom)<=dp(23f)
                if(!onHandle){val hit=boxes.indices.firstOrNull{boxes[it].contains(event.x,event.y)};if(hit!=null)selected=hit else{dragging=false;return true}}
                val b=boxes[selected];resizing=abs(event.x-b.right)<=dp(23f)&&abs(event.y-b.bottom)<=dp(23f)
                lastX=event.x;lastY=event.y;dragging=true;invalidate();return true
            }
            MotionEvent.ACTION_MOVE->{if(!dragging)return true;val b=boxes[selected];val dx=event.x-lastX;val dy=event.y-lastY
                if(resizing){val mw=min(dp(if(selected==1)150f else 48f),width-b.left);val mh=min(dp(if(selected==1)150f else 16f),height-b.top);b.right=(b.right+dx).coerceIn(b.left+mw,width.toFloat());b.bottom=(b.bottom+dy).coerceIn(b.top+mh,height.toFloat())}
                else{b.offset(dx.coerceIn(-b.left,width-b.right),dy.coerceIn(-b.top,height-b.bottom))}
                lastX=event.x;lastY=event.y;invalidate();return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL->{dragging=false;return true}
        }
        return true
    }
}
