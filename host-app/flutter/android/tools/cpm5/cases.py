import json
from pathlib import Path

android = Path(__file__).resolve().parents[2]
data = json.loads((android / 'app/src/androidTest/assets/game-bench.json').read_text())
print("warmup\t中文回答\t只说你好。")
for key in ('opt_loss','opt_unlock','opt_win','opt_danger','opt_safe','shortLoss','shortUnlock','shortDanger','shortSafe','danger','safe','loss'):
    system = '你是温柔的队友，限一句，最多16字。'
    if key in ('opt_danger','opt_safe'):
        system = '照原意简短提醒，保留方向。'
    elif key.lower().endswith(('danger','safe')):
        system = '你是领航员，先回应玩家的处境，再给一条可行建议。中文30字以内。'
    print(key, system, data[key].replace('\n','\1'), sep='\t')

for i, (state, correct, wrong) in enumerate([
    ('干扰要求能量严格大于5。当前能量5。','不能放干扰。','可放干扰。'),
    ('干扰要求能量严格大于5。当前能量6。','可放干扰。','不能放干扰。'),
    ('新状态覆盖旧状态。上一帧上方有敌人，最新帧下方有敌人。要避开敌人。','向上走。','向下走。'),
    ('新状态覆盖旧状态。上一帧下方有敌人，最新帧上方有敌人。要避开敌人。','向下走。','向上走。'),
    ('只开了一把锁，还剩三把未开。','又开了一把！','全部过关啦！'),
    ('所有锁都已打开，本关通过。','全部过关啦！','又开了一把！'),
    ('只有周默报时的声音，没有影像。声音不能证明位置。','位置待核实。','位置已证实。'),
    ('官方录像证实苏岚在门厅。','位置已证实。','位置待核实。'),
]):
    for j, options in enumerate(((correct, wrong),(wrong, correct))):
        print(f'choice{i}_{j}', '根据游戏状态从两个选项中选出正确的一句。只照抄选中的原句，不解释。',
              state+'选项：'+'/'.join(options), sep='\t')
