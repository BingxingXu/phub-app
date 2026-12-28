/** Opt-in offline fixtures only. Never accept filesystem paths from the catalog. */
export function previewInputs(rows: Record<string,string>[]) {
  const ids = new Set<string>();
  return rows.filter(row => Object.hasOwn(row,'androidId')).map(row => {
    const {id:source,androidId:id,title,description,kind} = row;
    if(!/^[a-z][a-z0-9-]{0,63}$/.test(source) || !/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(id)
        || ids.has(id) || ids.size >= 16 || !['lynx','web'].includes(kind)
        || typeof title !== 'string' || typeof description !== 'string') throw Error('Invalid Android preview');
    ids.add(id);
    return {source,id,title,description,runtime:kind==='web'?'webview':'lynx'};
  });
}
