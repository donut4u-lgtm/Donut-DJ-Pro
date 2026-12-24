package com.donut4u.djpro

import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer

class MainActivity : AppCompatActivity() {
 private lateinit var a: ExoPlayer
 private lateinit var b: ExoPlayer
 private lateinit var cross: SeekBar
 private lateinit var master: SeekBar
 private lateinit var box: LinearLayout
 private val pickA = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { u -> load(0,u) } }
 private val pickB = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { u -> load(1,u) } }
 override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); a=ExoPlayer.Builder(this).build(); b=ExoPlayer.Builder(this).build(); ui() }
 private fun ui() {
  box=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(14,14,14,14); setBackgroundColor(0xFF080B12.toInt()) }
  box.addView(TextView(this).apply { text="DONUT DJ PRO"; textSize=25f; gravity=Gravity.CENTER; setTextColor(0xFF00E5FF.toInt()); setPadding(0,12,0,16) })
  box.addView(deck(0)); box.addView(deck(1))
  box.addView(TextView(this).apply { text="MASTER MIXER  |  CROSSFADE A ↔ B"; setTextColor(-1); setPadding(0,16,0,4) })
  cross=SeekBar(this).apply { max=100; progress=50; setOnSeekBarChangeListener(listener()) }; box.addView(cross)
  master=SeekBar(this).apply { max=100; progress=100; setOnSeekBarChangeListener(listener()) }; box.addView(master)
  box.addView(TextView(this).apply { text="Supported formats depend on Android device codecs: MP3, WAV, FLAC, AAC, M4A, OGG."; setTextColor(0xFF9AA7B8.toInt()); textSize=11f; setPadding(4,14,4,4) })
  setContentView(ScrollView(this).apply { addView(box) }); volumes()
 }
 private fun deck(n:Int): LinearLayout {
  val p=if(n==0) a else b
  return LinearLayout(this).apply {
   orientation=LinearLayout.VERTICAL; setPadding(12,12,12,12); setBackgroundColor(if(n==0) 0xFF151E2B.toInt() else 0xFF211A2D.toInt())
   addView(TextView(this@MainActivity).apply { text=if(n==0) "DECK A" else "DECK B"; textSize=18f; setTextColor(if(n==0) 0xFF00E5FF.toInt() else 0xFFFF66C4.toInt()) })
   addView(TextView(this@MainActivity).apply { text="◎   VINYL / WAVEFORM DISPLAY   ◎"; gravity=Gravity.CENTER; textSize=17f; setTextColor(0xFFB0C2D8.toInt()); setPadding(0,12,0,12) })
   val row=LinearLayout(this@MainActivity).apply { orientation=LinearLayout.HORIZONTAL }
   row.addView(btn("LOAD") { if(n==0) pickA.launch(arrayOf("audio/*")) else pickB.launch(arrayOf("audio/*")) }, LinearLayout.LayoutParams(0,-2,1f))
   row.addView(btn("PLAY / PAUSE") { if(p.isPlaying) p.pause() else p.play() }, LinearLayout.LayoutParams(0,-2,1f))
   row.addView(btn("STOP") { p.pause(); p.seekTo(0) }, LinearLayout.LayoutParams(0,-2,1f)); addView(row)
  }
 }
 private fun load(n:Int,u:Uri) { val p=if(n==0) a else b; p.setMediaItem(MediaItem.fromUri(u)); p.prepare(); Toast.makeText(this,"Track loaded on Deck "+if(n==0) "A" else "B",Toast.LENGTH_SHORT).show() }
 private fun listener()=object:SeekBar.OnSeekBarChangeListener { override fun onProgressChanged(s:SeekBar?,v:Int,user:Boolean){ volumes() }; override fun onStartTrackingTouch(s:SeekBar?){}; override fun onStopTrackingTouch(s:SeekBar?){} }
 private fun volumes(){ if(!::cross.isInitialized || !::master.isInitialized) return; val x=cross.progress/100f; val m=master.progress/100f; a.volume=(1f-x)*m; b.volume=x*m }
 private fun btn(t:String,f:()->Unit)=Button(this).apply { text=t; textSize=10f; isAllCaps=false; setOnClickListener{f()} }
 override fun onDestroy(){ a.release(); b.release(); super.onDestroy() }
}
