import {useEffect,useRef,useState} from '@lynx-js/react'
import {getHostCapabilitySDK} from './host'
import {GameCommentary,type GameProfile} from './game-feedback'
import './game-canvas.css'

type Detail={detail:{json:string}}
declare module '@lynx-js/types' {
  interface IntrinsicElements {
    'game-canvas':{className:string;'document-html':string;bindsnapshot:(event:Detail)=>void}
  }
}

export function readSnapshot<S>(raw:string,valid:(value:unknown)=>value is S):S|undefined{
  if(typeof raw!=='string'||raw.length>2048)return
  try{
    const value:unknown=JSON.parse(raw)
    if(value && typeof value==='object' && !Array.isArray(value) && valid(value))return value
  }catch{ /* malformed frames are dropped */ }
}

// Bind one immutable document and profile per mount. Use a new key for another game.
export function GameCanvas<S extends object>(props:{
  html:string;profile:GameProfile<S>;valid:(value:unknown)=>value is S
  hud:(s:S)=>string; onSnapshot?:(s:S)=>void
}){
  const [session]=useState(()=>new GameCommentary(props.profile))
  const [active,setActive]=useState(false)
  const [pending,setPending]=useState(true)
  const [label,setLabel]=useState('需要 Android PHub 1.0.11+')
  const live=useRef(false)
  const enabled=useRef(false)
  const lock=useRef(true)
  function apply(value:boolean){
    enabled.current=value
    if(live.current)setActive(value)
  }
  async function update(op:'start'|'restore'){
    lock.current=true
    setPending(true)
    session.reset()
    if(op==='restore')apply(false)
    try{
      const ok=await getHostCapabilitySDK().agent.companion(op)
      if(live.current)apply(ok)
      else if(ok)await getHostCapabilitySDK().agent.companion('suspend')
    }catch{if(op==='restore')apply(false)}
    finally{lock.current=false;if(live.current)setPending(false)}
  }
  async function flush(){
    if(enabled.current && !(await session.flush()))apply(false)
  }
  useEffect(()=>{
    live.current=true
    void update('restore')
    const timer=setInterval(()=>{void flush()},450)
    return ()=>{
      live.current=false
      enabled.current=false
      clearInterval(timer)
      session.reset()
      void getHostCapabilitySDK().agent.companion('suspend').catch(()=>{})
    }
  },[])
  function receive(e:Detail){
    'background only'
    const state=readSnapshot(e.detail.json,props.valid)
    if(!state)return
    setLabel(props.hud(state))
    if(enabled.current){session.observe(state);void flush()}
    props.onSnapshot?.(state)
  }
  return <view className="gcPage">
    <view className="gcBar">
      <view accessibility-label="陪玩设置" className={active?'gcBuddy gcActive':'gcBuddy'} bindtap={()=>{if(!lock.current)void update('start')}}>
        <text className="gcText">{pending?'···':'✦'}</text>
      </view>
      <text className="gcInfo">{label}</text>
    </view>
    <view className="gcViewport"><game-canvas className="gcSurface" document-html={props.html} bindsnapshot={receive}/></view>
  </view>
}
