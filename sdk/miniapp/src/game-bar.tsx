import {useEffect, useState} from '@lynx-js/react'
import {gameSound} from './host'
import './game-bar.css'

export function GameBar({track,playing,active,locked,pending,buddy,pause}:{
  track:string;playing:boolean;active:boolean;locked:boolean;pending:boolean
  buddy:()=>void;pause:()=>void
}){
  const [audio,setAudio]=useState(true)
  useEffect(()=>{
    gameSound(playing && audio ? track : 'off')
    return ()=>gameSound('off')
  },[track,playing,audio])
  return <view className="gameBar">
    <view accessibility-label={locked?'接管':'角色陪伴'} className={'gameBuddy'+(active?' buddyOn':'')} bindtap={()=>{if(!pending)buddy()}}>
      <text className="gameBarText">{pending?'···':locked?'↩':'✦'}</text>
    </view>
    <view accessibility-label={audio?'关闭音乐':'开启音乐'} className="gameToggle"  bindtap={()=>setAudio(!audio)}>
      <text className="gameBarText">{audio?'♫':'×'}</text>
    </view>
    <view accessibility-label="暂停" className="gamePause" bindtap={pause}><text className="gameBarText">Ⅱ</text></view>
  </view>
}
