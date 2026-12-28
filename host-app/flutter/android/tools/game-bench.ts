// Run with Bun to refresh the public test fixtures after game prompt changes.
import {describeGame} from '../../../../../miniapps/ice-x/src/host'
import {create} from '../../../../../miniapps/ice-x/src/game'
import {snapshot, IceCompanion, scenario, descriptor} from '../../../../../miniapps/ice-x/src/adapter'
import {dialogue, evidenceCards} from '../../../../../miniapps/silent-seven/src/game/script'

const state = {...snapshot(create()), phase: 'play' as const}
const coach = new IceCompanion()
const hurt = {...state, lives:1}
coach.react('损失一条生命', {...state,lives:2}, 0)
const loss = coach.react('损失一条生命',hurt,3500).model!.prompt
const unlock = coach.react('成功解锁',{...hurt,locks:hurt.locks.slice(1)},6000).model!.prompt
const win = coach.react('闯关成功',{...hurt,locks:[],phase:'clear',distance:0,direction:''},9000).model!.prompt
const danger = {...hurt,guards:[{position:757,stunned:false}],fuel:4}
const safe = {...danger,guards:[{position:757,stunned:true}],fuel:60}
const data = {
  案件:'静音七秒，22:17台长在档案室遇害，林晓、周默、苏岚中一人作案，声音不能单独证明位置。',
  回合:7, 阶段:'侦探调档', 余调档:1, 证据:[evidenceCards.lobby.description],
  最新公开发言:'周默：我每天都把杯子放在同一个位置。倒是苏岚，七秒钟里你在哪儿？',
  可调档:[dialogue.inspectEntrance.label,dialogue.inspectPlaylist.label],
}
const vote = {...data,回合:8,阶段:'密封投票',余调档:0,证据:[...data.证据,evidenceCards.playlist.description],可调档:[]}
const radio = (state:typeof data,event:string) => JSON.stringify({state,event,announce:true})
// Reproduce the earlier full prompts from the same snapshots for paired replay.
const legacy = (s:Parameters<typeof scenario>[0],event?:string,tone?:string) =>
  describeGame(descriptor,s)+'\n'+(event?
    '刚才：'+event+'。'+tone+'。像并肩玩的朋友，先共情，紧扣事实。用角色语气说一句短中文，不下实时方向指令，不照念字段、不说教、不夸大。':
    '你是领航员，先回应玩家的处境，再给一条可行建议。中文30字以内。')
const fixtures = {
  loss:legacy(hurt,'损失一条生命','连续两次失去生命，承认这段难，安慰并留出喘息空间，别催促'),
  unlock:legacy({...hurt,locks:hurt.locks.slice(1)},'成功解锁','之前失去2条命，这次又开了一把锁。接住失而复得的喜悦，肯定调整和坚持'),
  win:legacy({...hurt,locks:[],phase:'clear',distance:0,direction:''},'闯关成功','为一起收齐所有锁庆祝，点出坚持到最后的成就'),
  danger:legacy(danger), safe:legacy(safe),
  opt_loss:loss, opt_unlock:unlock, opt_win:win, opt_danger:scenario(danger), opt_safe:scenario(safe),
  brief_loss:'游戏里连掉两条命，像队友一样用十个字安慰我，别催重来。',
  brief_unlock:'刚才掉命后又开了一把锁。用十个字为我欢呼，别说通关。',
  brief_win:'所有锁都开了，通关了！用十个字和队友庆祝。',
  brief_danger:scenario(danger), brief_safe:scenario(safe),
  investigate:radio(data,'轮到侦探调档，建议一项可选记录'),
  vote:radio(vote,'即将密封投票，提醒核对证据，不替玩家决定'),
  testimony:radio({...data,回合:1,阶段:'开场陈述',余调档:2,证据:[],可调档:[],
    最新公开发言:'周默：你听见的声音没错。每晚我都这样报时，今晚也不例外。'},'首份证词，提醒一处待核实的信息'),
  shortLoss:'连续两次掉命，还剩一命，已开的锁保留。安慰我，别催重来。',
  shortUnlock:'刚刚连续掉命后又开了一把锁，还没过关。和我分享这次突破。',
  shortDanger:'右边紧挨着活跃追兵。能量4，放干扰要5。出口有上、右、下。现在怎么避险？',
  shortSafe:'右边追兵已被困住，能量充足。最近的锁第一步向右，出口有上、右、下。下一步怎么走？',
}
await Bun.write(new URL('../app/src/androidTest/assets/game-bench.json',import.meta.url),JSON.stringify(fixtures,null,2)+'\n')
