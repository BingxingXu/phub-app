import {expect, test} from 'bun:test';
import {previewInputs} from './preview_inputs';

test('different projects on the same engine get separate preview packages',()=>{
  const row = {kind:'web',id:'one',androidId:'11111111-1111-4111-8111-111111111111',title:'a',description:'b'};
  const two={...row,id:'two',androidId:'22222222-1111-4111-8111-111111111111'};
  expect(previewInputs([{kind:'other'},row,two]).map(a=>a.runtime+'/'+a.id)).toEqual(['webview/'+row.androidId,'webview/'+two.androidId]);
  expect(previewInputs([])).toEqual([]);
  for(const bad of [{id:'../unsafe'}, {androidId:'duplicate'}, {kind:'unknown'}])
    expect(()=>previewInputs([{...row,...bad}])).toThrow();
  expect(()=>previewInputs([row,row])).toThrow();
});
