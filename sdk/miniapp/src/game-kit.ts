import {gameSound,GameRoster, GameSession, FeedbackQueue, describeGame, getHostCapabilitySDK,
  type LiveCoach, type LiveState, type GameRules, type GameAction, type AgentTurn, type SeatGrant} from './host'

export type Reaction = {text:string; tone?:string; priority?:number}
export interface ArcadeRules<S,O,V> extends GameRules<S,O,V>{
  seats:string[]
  policy:(turn:AgentTurn<O>)=>string
  // A timed game exposes a wait action. Input and wait each resolve one step.
  delay:(view:V)=>number
  react:(event:string,view:V)=>Reaction
}
const agent=()=>getHostCapabilitySDK().agent

/** Owns a single foreground match. UI drives the clock and pauses on menus. */
export class GameKit<S,O,V>{
  readonly session:GameSession<S,O,V>
  readonly roster:GameRoster<S,O,V>
  private live?: {coach: LiveCoach; project: (view:V, events:readonly string[])=>LiveState}
  private opening=false
  private liveGeneration=0
  private bindings=new Map<string,SeatGrant>()
  private queue=new FeedbackQueue()
  private generation=0
  private inFlight=false
  private epoch=0
  private flight?:object
  private lastLine=''
  private lastAt=-Infinity
  private previous=''
  companion=false
  note=''
  constructor(readonly spec:ArcadeRules<S,O,V>,seed:number){
    this.session=new GameSession(spec,seed)
    this.roster=new GameRoster(this.session,spec.seats)
    this.roster.join(this.player)
    for(const seat of spec.seats.slice(1))this.roster.fill(seat,spec.policy)
  }
  get player(){return this.spec.seats[0]}
  get auto(){return this.roster.controller(this.player)==='delegated'}
  get busy(){return this.inFlight}
  get over(){return this.session.status().finished}
  get view(){return this.session.publicView()}
  get actions(){return this.auto?[]:this.session.legalActions(this.player)}
  get cloud(){return this.bindings.size>0}
  isCloud(seat:string){return this.bindings.has(seat)}
  get delay(){return this.spec.delay(this.view)||(this.auto?1100:0)}
  // The caller selects public fields explicitly. Never serialize the internal game state.
  async startLiveCoach(project: (view:V, events:readonly string[])=>LiveState) {
    if(this.opening||this.live||this.companion||this.auto||this.cloud||this.over)throw new Error('当前无法开启实时陪玩')
    const token=++this.liveGeneration
    this.opening=true
    try {
      const coach=await agent().startLiveCoach(project(this.view,[]))
      if(token!==this.liveGeneration||this.over){await coach.stop();return}
      this.live={coach,project}
      void this.publishLive([])
    }finally{this.opening=false}
  }
  async stopLiveCoach(){
    this.liveGeneration++
    const live=this.live
    this.live=undefined
    await live?.coach.stop()
  }
  private async publishLive(events:readonly string[]){
    const live=this.live
    if(!live)return
    try {await live.coach.update(live.project(this.view,[...events]))}
    catch {
      if(this.live===live)await this.stopLiveCoach().catch(()=>{})
    }
  }
  async restoreCompanion(){
    const generation=this.generation
    if(this.live||this.opening||this.companion||this.auto||this.cloud)return
    const active=await agent().companion('restore').catch(()=>false)
    if(this.generation===generation&&!this.live&&!this.opening)this.companion=active
    else if(active)await agent().companion('suspend').catch(()=>false)
  }
  async configureCompanion(){
    if(this.live||this.opening||this.auto||this.cloud)throw new Error('请先接管')
    const version=this.generation
    const active=await agent().companion('start')
    if(version!==this.generation||this.live||this.opening){
      if(active)await agent().companion('suspend')
      return
    }
    this.companion=active
    this.note=active?'我在，咱们一起玩。':'已结束陪玩'
    this.queue.reset()
    this.previous=''
  }
  pause(){
    this.epoch++
    void this.stopLiveCoach().catch(()=>{})
    this.roster.cancel()
    this.inFlight=false
    this.queue.reset()
    if(this.companion)void agent().companion('invalidate').catch(()=>{})
  }
  reclaim(){
    this.pause()
    this.generation++
    for(const [seat,grant] of this.bindings){
      void grant.release().catch(()=>{})
      if(seat!==this.player){this.roster.leave(seat);this.roster.fill(seat,this.spec.policy)}
    }
    this.bindings.clear()
    if(this.auto)this.roster.reclaim(this.player)
  }
  async close(){
    this.reclaim()
    if(this.companion){
      this.companion=false
      await agent().companion('suspend').catch(()=>false)
    }
  }
  async bind(seat:string,cloud:boolean){
    if(!this.spec.seats.includes(seat)||this.bindings.has(seat)||this.over)throw new Error('席位不可用')
    const version=++this.generation
    this.pause()
    if(this.companion){
      await agent().companion('suspend')
      this.companion=false
    }
    if(version!==this.generation)return
    if(this.auto&&seat===this.player)this.roster.reclaim(seat)
    if(!cloud){
      if(seat!==this.player)throw new Error('该席已由本地策略补位')
      this.roster.delegate(seat,this.spec.policy)
      return
    }
    const grant=await agent().authorizeSeat(seat)
    if(version!==this.generation){await grant.release();return}
    const decide=({observation,actions,seat:id}:AgentTurn<O>)=>grant.choose({
      seat:id,observation:describeGame(this.spec.descriptor,observation),actions:[...actions]
    })
    if(seat===this.player)this.roster.delegate(seat,decide)
    else {this.roster.leave(seat);this.roster.fill(seat,decide)}
    this.bindings.set(seat,grant)
  }
  async turn(id?:string){
    if(this.busy||this.over)return
    if(!this.auto&&!this.actions.some(a=>a.id===id))return
    const epoch=this.epoch
    this.inFlight=true
    try{
      const events=await this.roster.turn(this.session.version,this.auto?{}:{[this.player]:id!})
      if(epoch!==this.epoch)return
      if(this.live && !this.over)void this.publishLive(events)
      const name=events[0]
      if(name)this.react(name)
      if(name || (id && id!=='wait'))gameSound(
        ['hit','chain','block','dodge','pick','upgrade','round','win','jump'].includes(name)?name==='jump'?'jump':name==='round'||name==='win'?'win':'pick':
        ['hurt','leak','lost','fall'].includes(name)?'hurt':'tap')
      if(this.over||Array.from(this.bindings.values()).some(g=>!g.remaining)){
        this.reclaim()
        if(!this.over)return '授权额度用完，已暂停。'
      }
    }catch{
      if(epoch!==this.epoch)return
      this.reclaim()
      return '这轮未提交，已交还控制。已用的角色调用仍会计数。'
    }finally{if(epoch===this.epoch)this.inFlight=false}
  }
  private react(name:string){
    const {text,tone,priority=1}=this.spec.react(name,this.view)
    const now=Date.now()
    if(text!==this.lastLine||now-this.lastAt>2500){
      this.note=text
      this.lastAt=now
      this.lastLine=text
    }
    if(!this.companion||this.over||(!tone && this.session.version>1))return
    const prompt=describeGame(this.spec.descriptor,this.session.observe(this.player))+
      '\n之前：'+(this.previous||'刚开始')+'。刚才：'+text+'。'+(tone||'第一次操作，回应具体动作')+'。动作和现场文字只作事实参考，保持所选角色自己的口吻。别催、不报数，不重复。'
    this.previous=text
    if(this.queue.offer({name,prompt,priority,ttl:24000},now))
      void agent().companion('invalidate').catch(()=>{})
    void this.flush()
  }
  async flush(){
    if(!this.companion||this.flight)return
    const epoch=this.epoch
    const flight=this.flight={}
    try{
      const active=await agent().companion('status')
      if(epoch!==this.epoch)return
      if(!active){this.companion=false;this.queue.reset();return}
      const packet=this.queue.take(Date.now())
      if(packet)await agent().companion('event',packet)
    }catch{ /* local feedback remains available on older hosts */ }
    finally{if(flight===this.flight)this.flight=undefined}
  }
}

export function seeded(seed:number){
  let state=seed%2147483647||1
  return {next:(count:number)=>Math.floor((state=state*16807%2147483647)/2147483647*count),
    get seed(){return state}}
}
export const option=(id:string,label:string):GameAction=>({id,label})
