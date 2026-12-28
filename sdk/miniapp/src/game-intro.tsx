import {type ReactElement,useEffect,useRef,useState} from '@lynx-js/react'
import './game-intro.css'
import {getHostCapabilitySDK} from './host'

type Page = readonly [string,string]
export type GameIntro = { title:string; pages:readonly [Page,Page,Page] }
// Some games pin a previous host.ts while sharing this opening.
type OpeningSpeech = {
  speak(line:string, options:{interrupt:boolean;onProgress:(position:number)=>void}):Promise<string>
  stop():Promise<void>
}
type Speaker = {
  tts?:unknown
  gameIntro?:(line:string,done:(status:string)=>void)=>void
  gameIntroPosition?:(done:(permille:number)=>void)=>void
}
function speaker(){
  'background only';
  if(typeof NativeModules==='undefined')return
  return NativeModules.MiniAppHost as Speaker|undefined
}

// Mount the game only after leaving the board: no clocks, music or bot turns behind it.
export function GameOpening({intro,Game}:{intro:GameIntro;Game:()=>ReactElement}){
  const [index,select]=useState(0)
  const [paused,pause]=useState(false)
  const [muted,mute]=useState(false)
  const [audio,available]=useState(false)
  const [copy,write]=useState({index:-1,count:0})
  const [loading,wait]=useState(false)
  const page=intro.pages[index]
  const revealed=useRef(-1)
  useEffect(()=>{
    if(!page)return
    const chars=Array.from(page[1])
    const prefix=Array.from(page[0]).length+1
    const line=page.join('。')
    let live=true,finished=false,pending=false,reported=false
    let cursor=0
    const start=Date.now()
    let timer:ReturnType<typeof setTimeout>
    let tick:ReturnType<typeof setInterval>
    const host=speaker()
    const sdk: {tts?:OpeningSpeech} & ReturnType<typeof getHostCapabilitySDK> = getHostCapabilitySDK()
    const tts=typeof host?.tts==='function' ? sdk.tts : undefined
    function stop(){
      if(tts)void tts.stop().catch(()=>{})
      else try { host?.gameIntro?.('',()=>{}) } catch {}
    }
    function progress(position:number){
      if(!live||finished||!Number.isFinite(position))return
      reported=true
      if(position<0)return
      if(position*(prefix+chars.length)>1000*prefix)wait(false)
      show(Math.ceil((prefix+chars.length)*position/1000)-prefix)
    }
    function show(n:number){
      if(!live||revealed.current===index)return
      cursor=Math.min(chars.length,Math.max(cursor,n))
      write({index,count:cursor})
    }
    function complete(){
      if(!live||finished)return
      finished=true
      clearInterval(tick)
      clearTimeout(timer)
      wait(false)
      show(chars.length)
      timer=setTimeout(()=>{if(live)select(index+1)},1400)
    }
    function silent(){
      if(!live||finished)return
      wait(false)
      clearInterval(tick)
      clearTimeout(timer)
      const from=Date.now()
      const speed=Math.max(85,3000/chars.length)
      tick=setInterval(()=>{
        show(1+Math.floor((Date.now()-from)/speed))
        if(Date.now()-from>=Math.max(3500,chars.length*145))complete()
      },80)
    }
    if(paused){
      wait(false)
      write({index,count:chars.length})
      return
    }
    revealed.current=-1
    show(0)
    if(muted||(!tts&&!host?.gameIntro))silent()
    else {
      wait(true)
      available(true)
      if(!tts && host)tick=setInterval(()=>{
        // Older hosts only signal completion. Estimate until a playback sample arrives.
        if(!reported&&Date.now()-start>1300){
          wait(false)
          show(Math.floor((Date.now()-start-1300)/190))
        }
        if(pending||!host.gameIntroPosition)return
        pending=true
        try {
          host.gameIntroPosition(position=>{
            pending=false
            progress(position)
          })
        } catch { pending=false }
      },90)
      timer=setTimeout(()=>{
        if(!live)return
        complete()
        stop()
      },Math.max(28000,line.length*650))
      function done(status:string){
        if(!live||finished)return
        if(status==='off'){available(false);silent()}
        else complete()
      }
      if(tts){
        void tts.speak(line,{interrupt:true,onProgress:progress}).then(done,()=>done('off'))
      }else{
        try { host?.gameIntro?.(line,done) } catch { done('off') }
      }
    }
    return ()=>{
      live=false
      clearTimeout(timer)
      clearInterval(tick)
      if(!muted)stop()
    }
  },[index,paused,muted])
  if(!page)return <Game/>
  const count=copy.index===index?copy.count:0
  const preview=page[1].split(/[。！？]/)[0]
  const hint=Array.from(preview).slice(0,28).join('')+(Array.from(preview).length>28?'…':'。')
  return <view className="giBackdrop">
    <view className="giBoard">
      <view className="giTop">
        <view className="giPin"/><text className="giName">{intro.title}</text>
        <text className="giTag">{loading?'语音准备中':'玩法说明'}</text>
      </view>
      <view className="giPaper">
        <view className="giRail">
          {intro.pages.map((_,i)=><view key={i} className={'giMark'+(i<=index?' giLit':'')}/>)}
        </view>
        <view className="giHeading">
          <text className="giNo">{'0'+(index+1)}</text>
          <text className="giHeadline">{page[0]}</text>
          {audio&&<view className="giAudio" bindtap={()=>mute(!muted)}><text className="giLabel">{muted?'开声音':'静音'}</text></view>}
        </view>
        <text className="giCopy" bindtap={()=>{revealed.current=index;write({index,count:Array.from(page[1]).length})}}>
          {count?Array.from(page[1]).slice(0,count).join(''):hint+'  轻触查看全文'}
        </text>
      </view>
      <view className="giFoot">
        <view className="giKey" bindtap={()=>select((index+2)%3)}><text className="giLabel">上一页</text></view>
        <view className="giKey" bindtap={()=>pause(!paused)}><text className="giLabel">{paused?'继续':'暂停'}</text></view>
        <view className="giKey" bindtap={()=>select(index+1)}><text className="giLabel">{index===2?'完成':'下一页'}</text></view>
        <view className="giEnter" bindtap={()=>select(3)}><text className="giGo">进入游戏</text></view>
      </view>
    </view>
  </view>
}
