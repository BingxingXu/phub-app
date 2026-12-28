import {useState,useEffect,type ReactNode} from '@lynx-js/react'
import {GameKit,type ArcadeRules} from './game-kit'
import type {GameAction} from './host'
import {GameBar} from './game-bar'
import './arcade.css'

export function Arcade<S,O,V>({rules,title,credit,help,board,score,summary,theme}:{
  rules:ArcadeRules<S,O,V>;title:string;credit:string;help:string;theme:string
  board:(v:V,play:(id:string)=>void,wide:boolean)=>ReactNode
  score:(v:V)=>string;summary:(v:V)=>string
}){
 const [game,setGame]=useState(()=>new GameKit(rules,37))
 const [mode,setMode]=useState<'ready'|'play'|'menu'|'confirm'|'replay'>('ready')
 const [wide,resize]=useState(false)
 const [frame,seek]=useState(0)
 const [notice,say]=useState('')
 const [pending,wait]=useState(false)
 const [,refresh]=useState(0)
 const draw=()=>refresh(n=>n+1)
 const rev=game.session.version
 const playing=mode==='play'
 const replay=mode==='replay'
 const v=replay?game.session.replay()[frame].view:game.view
 const controls=game.actions.filter(a=>a.id!=='wait')
 function menu(){
   if(pending)return
   game.pause()
   say('')
   setMode('menu')
 }
 async function play(id?:string){
   if(pending||!playing||game.busy||game.over)return
   if(id&&game.auto){game.reclaim();draw();return}
   const result=game.turn(id)
   if(game.cloud)draw()
   const error=await result
   if(error){say(error);setMode('menu')}
   draw()
 }
 useEffect(()=>{
   if(!playing||game.over||!game.delay)return
   const timer=setTimeout(()=>{void play(game.auto?undefined:'wait')},game.delay)
   return ()=>clearTimeout(timer)
 },[mode,game,rev,game.auto,game.busy])
 useEffect(()=>{
   if(!playing||!game.companion)return
   const timer=setInterval(()=>{void game.flush()},450)
   return ()=>clearInterval(timer)
 },[mode,game,game.companion])
 useEffect(()=>{
   if(!replay)return
   const timer=setTimeout(()=>{
     if(frame+1<game.session.replay().length)seek(frame+1)
     else setMode('menu')
   },rules.seats.length===2?950:200)
   return ()=>clearTimeout(timer)
 },[frame,mode,game])
 useEffect(()=>{
   let live=true
   void game.restoreCompanion().then(()=>{if(live)draw()})
   return ()=>{live=false;void game.close()}
 },[game])
 async function buddy(){
   if(game.auto||game.cloud){take();return}
   if(pending||replay)return
   const before=mode
   game.pause()
   wait(true)
   setMode('confirm')
   try{await game.configureCompanion();setMode(before)}
   catch{say('未开启陪玩，可继续本地游戏。');setMode('menu')}
   finally{wait(false)}
 }
 async function configure(op:()=>Promise<void>,resume=true){
   if(pending)return
   wait(true)
   try{await op();say('');if(resume)setMode('play')}
   catch{say('未获授权，请检查宿主版本或使用本地模式。')}
   finally{wait(false)}
 }
 function start(){
   if(game.over){setGame(new GameKit(rules,Date.now()%2147483646+1));seek(0)}
   setMode('play')
 }
 function take(){game.reclaim();draw();setMode('play')}
 function button(name:string,tap:()=>void,cls='control'){
   return <view key={name} className={cls} bindtap={tap}><text className="btnText">{name}</text></view>
 }
 function choice(a:GameAction){
   return <view key={a.id} className={'control n'+controls.length} bindtap={()=>play(a.id)}><text className="btnText">{a.label}</text></view>
 }
 return <view className={'arc '+theme+(wide?' wide':'')} bindlayoutchange={e=>{
   const {width,height}=e.detail||e.params
   if(width&&height)resize(width>height)
 }}>
  <GameBar track={theme} active={game.companion} locked={game.cloud||game.auto} pending={pending}
    playing={playing&&!game.over} buddy={buddy} pause={menu}/>
  <view className="top"><text className="title">{title}</text><text className="score">{score(v)}</text>

  </view>
  <view className="middle">
   <view className="stage">{board(v,play,wide)}</view>
   <view className="desk">
    <text className="caption">{replay?'回看 · '+frame:game.over?'本局结束':mode==='ready'?'玩法':game.busy?'角色思考中':game.auto?'代玩中':game.cloud?'对手 · 云端角色':game.companion?'陪玩中':'现场'}</text>
    <text className="message">{replay?summary(v):game.over?summary(v):mode==='ready'?help:game.note||summary(v)}</text>
    <view className="keys">
     {replay?button('结束回看',menu,'start'):game.over||mode==='ready'?button(game.over?'再来一局':'开始游戏',start,'start'):
       game.auto||game.cloud&&game.busy?button('立即接管',take,'start'):controls.map(choice)}
    </view>
    <text className="foot">{playing&&!game.over?summary(v):credit}</text>
   </view>
  </view>
  {mode==='menu'&&<view className="veil"><view className="sheet">
    <text className="title">{title} · 暂停</text>
    <text className="message">{pending?'请在宿主中确认':notice||help}</text>
    {!game.over&&<view className="tools">
     {game.auto||game.cloud?button('全部接管',take):button('陪玩设置',()=>configure(()=>game.configureCompanion()))}
     {button('本地代玩',()=>configure(async()=>{game.reclaim();await game.bind(game.player,false)}))}
    </view>}
    {!game.over&&<view className="tools">
     {button(game.auto?'自己操作':'角色代玩',()=>game.auto?take():configure(()=>game.bind(game.player,true),rules.seats.length===1))}
     {rules.seats.length>1?button(game.isCloud(rules.seats[1])?'对手已就位':'角色补位',()=>configure(()=>game.bind(rules.seats[1],true),false)):
       button('玩法',()=>say(help))}
    </view>}
    <view className="tools">
     {button('回看',()=>{if(!rev){say('开始后可回看本局。');return}void game.close();seek(Math.max(0,game.session.replay().length-55));setMode('replay')})}
     {button(game.over?'返回':rev?'继续':'开始',()=>setMode('play'))}
    </view>
    <text className="foot">{credit}</text>
  </view></view>}
 </view>
}
