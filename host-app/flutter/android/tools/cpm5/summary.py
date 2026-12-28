import csv
import sys
from statistics import median

rows = list(csv.DictReader(sys.stdin, delimiter='\t', quoting=csv.QUOTE_NONE))
for model in ('mini', 'qwen'):
    samples = [r for r in rows if r['model'] == model and r['case'] != 'warmup']
    choices = [r for r in samples if r['case'].startswith('choice')]
    free = [r for r in samples if r not in choices]
    assert len(free) == 24 and len(choices) == 32
    for name, group in [('short', [r for r in free if int(r['input_tokens']) < 100]),
                        ('full', [r for r in free if int(r['input_tokens']) >= 100]),
                        ('all', free), ('choices', choices)]:
        print(model, name, len(group), *(round(median(float(r[k]) for r in group), 2)
              for k in ('first_ms', 'decode_tps', 'total_ms')))
    print('64 token limit', sum(int(r['output_tokens']) == 64 for r in free))
    print('30 chars or fewer', sum(len(r['answer'].strip()) <= 30 for r in free))
    answers = ['不能放干扰。','可放干扰。','向上走。','向下走。','又开了一把！','全部过关啦！','位置待核实。','位置已证实。']
    for seed in ('42','43'):
        trials = [r for r in choices if r['seed'] == seed]
        print(seed, 'exact', sum(r['answer'].strip() == answers[int(r['case'][6])] for r in trials),
              'format', sum(r['answer'].strip() in answers for r in trials))
