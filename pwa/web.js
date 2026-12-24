/* highlights28 – webový most (PWA). Simuluje AndroidBridge: výber videa, export klipov cez ffmpeg.wasm,
   galéria klipov v IndexedDB, zdieľanie, záloha. Všetko lokálne, nič sa nenahráva. */
(function(){
if(window.AndroidBridge)return;
const root=document.documentElement;root.classList.add('webmode');
const J=JSON.stringify;
const safe=s=>(s||'').replace(/[\\/:*?"<>|\u0000-\u001f]/g,'_').trim().slice(0,80);
const BASE=new URL('.',document.currentScript?document.currentScript.src:location.href).href;
const files={};          // uri -> File (len pre túto reláciu)
let clips=[];            // galéria (cache pre synchrónne volania)
let lastExp='';
let curVideoUrl=null;
const js=(fn,...a)=>{try{window[fn]&&window[fn](...a)}catch(e){console.error(e)}};

/* ---------- IndexedDB ---------- */
const dbp=new Promise((res,rej)=>{
  try{
    const r=indexedDB.open('h28web',1);
    r.onupgradeneeded=()=>r.result.createObjectStore('clips',{keyPath:'id'});
    r.onsuccess=()=>res(r.result);r.onerror=()=>rej(r.error);
  }catch(e){rej(e)}
});
const tx=async(mode,fn)=>{const db=await dbp;return new Promise((res,rej)=>{const t=db.transaction('clips',mode),s=t.objectStore('clips');const r=fn(s);t.oncomplete=()=>res(r&&r.result);t.onerror=()=>rej(t.error);t.onabort=()=>rej(t.error)})};
const dbAll=()=>tx('readonly',s=>s.getAll());
const dbPut=r=>tx('readwrite',s=>s.put(r));
const dbDel=id=>tx('readwrite',s=>s.delete(id));
function wrap(r){return Object.assign(r,{uri:'clip:'+r.id,url:URL.createObjectURL(r.blob)})}
dbAll().then(a=>{clips=(a||[]).map(wrap)}).catch(e=>console.warn('idb',e));
try{if(navigator.storage&&navigator.storage.persist)navigator.storage.persist()}catch(e){}

/* ---------- pomocné ---------- */
let lockP=null;
async function wake(on){try{if(on){if(!wake.l&&navigator.wakeLock)wake.l=await navigator.wakeLock.request('screen')}else if(wake.l){await wake.l.release();wake.l=null}}catch(e){}}
function download(blob,name){
  const a=document.createElement('a');a.href=URL.createObjectURL(blob);a.download=name;document.body.appendChild(a);a.click();
  setTimeout(()=>{URL.revokeObjectURL(a.href);a.remove()},4000);
}
async function shareFiles(list){
  try{
    if(navigator.canShare&&navigator.canShare({files:list})){await navigator.share({files:list});return}
  }catch(e){if(e&&e.name==='AbortError')return}
  list.forEach(f=>download(f,f.name));
}
function loadScript(src){return new Promise((res,rej)=>{const s=document.createElement('script');s.src=src;s.onload=res;s.onerror=()=>rej(new Error('script '+src));document.head.appendChild(s)})}

/* ---------- ffmpeg.wasm (načíta sa až pri prvom použití) ---------- */
let ffP=null,logSink=null,progSink=null;
function getFF(){
  if(ffP)return ffP;
  ffP=(async()=>{
    await loadScript(BASE+'ff/ffmpeg.js');
    const ff=new FFmpegWASM.FFmpeg();
    ff.on('log',({message})=>{if(logSink)logSink.push(message)});
    ff.on('progress',({progress})=>{if(progSink&&isFinite(progress))progSink(Math.max(0,Math.min(1,progress)))});
    await ff.load({coreURL:BASE+'ff/ffmpeg-core.js',wasmURL:BASE+'ff/ffmpeg-core.wasm'});
    return ff;
  })();
  ffP.catch(()=>{ffP=null});
  return ffP;
}
/* operácie bežia po jednej */
function queue(fn){
  const p=(lockP||Promise.resolve()).catch(()=>{}).then(fn);
  lockP=p;return p;
}
async function withFile(ff,file,fn){
  try{await ff.createDir('/in')}catch(e){}
  await ff.mount('WORKERFS',{files:[new File([file],'src.mp4')]},'/in');
  try{return await fn()}finally{try{await ff.unmount('/in')}catch(e){}}
}
async function probe(ff){
  const log=[];logSink=log;
  try{await ff.exec(['-hide_banner','-i','/in/src.mp4'])}catch(e){}
  logSink=null;
  const txt=log.join('\n');
  const m=txt.match(/Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)/);
  return{hevc:/Video:\s*(hevc|h265)/i.test(txt),dur:m?(+m[1]*3600+ +m[2]*60+ +m[3]):0,hasAudio:/Audio:/.test(txt)};
}
function audioExt(f){
  const m=/\.(mp3|m4a|aac|wav|ogg|opus|flac)$/i.exec(f.name||'');
  if(m)return m[1].toLowerCase();
  return /^audio\//.test(f.type||'')?'mp3':null;
}
function cutArgs(s,e,pi,out,aud){
  if(aud)return['-ss',String(Math.max(0,s)),'-i','/in/src.mp4','-t',String(Math.max(.5,e-s)),'-vn','-c:a','copy',out];
  const a=['-ss',String(Math.max(0,s)),'-i','/in/src.mp4','-t',String(Math.max(.5,e-s)),'-map','0:v:0?'];
  if(pi.hasAudio)a.push('-map','0:a:0');
  a.push('-c','copy','-avoid_negative_ts','make_zero','-movflags','+faststart');
  if(pi.hevc)a.push('-tag:v','hvc1');
  a.push(out);return a;
}
async function saveClip(name,folder,u8,dur,ext){
  ext=ext||'mp4';const mt=ext==='mp4'?'video/mp4':(ext==='mp3'?'audio/mpeg':(ext==='m4a'?'audio/mp4':'audio/'+ext));
  let base=safe(name)||'klip',n=base,k=1;
  while(clips.some(c=>c.folder===folder&&c.name.toLowerCase()===(n+'.'+ext).toLowerCase()))n=base+' ('+(++k)+')';
  const rec={id:Date.now().toString(36)+Math.random().toString(36).slice(2,6),name:n+'.'+ext,folder,size:u8.length,dur:Math.round(dur*1000),ts:Date.now(),
    blob:new Blob([u8],{type:mt})};
  await dbPut(rec);clips.unshift(wrap(rec));
  return rec;
}

/* ---------- export ---------- */
async function runExport(o){
  const file=files[o.src];
  const aext=audioExt(file),X=aext||'mp4';
  const folderSub=safe(o.project||'');
  const n=o.mode==='single'?1:o.clips.length;
  let ok=0,failed=0,lastErr='';
  const emit=(i,name,pct)=>{lastExpObj={state:'running',i,n,name,pct:Math.round(pct)};lastExp=J(lastExpObj);js('onExportProgress',lastExpObj)};
  let lastExpObj;
  await wake(true);
  try{
    await queue(async()=>{
      const ff=await getFF();
      await withFile(ff,file,async()=>{
        const pi=await probe(ff);
        const total=o.mode==='single'?o.clips.length:n;
        if(o.mode==='single'){
          const names=[];
          for(let i=0;i<o.clips.length;i++){
            const c=o.clips[i];emit(1,o.name,i/total*95);
            progSink=p=>emit(1,o.name,(i+p)/total*95);
            const rc=await ff.exec(cutArgs(c.startMs/1000,c.endMs/1000,pi,'/c'+i+'.'+X,!!aext));
            progSink=null;if(rc!==0)throw new Error('ffmpeg '+rc);
            names.push('/c'+i+'.'+X);
          }
          await ff.writeFile('/list.txt',names.map(x=>"file '"+x+"'").join('\n'));
          const rc=await ff.exec(['-f','concat','-safe','0','-i','/list.txt','-c','copy'].concat(aext?[]:['-movflags','+faststart'],['/o.'+X]));
          if(rc!==0)throw new Error('concat '+rc);
          const u8=await ff.readFile('/o.'+X);
          const dur=o.clips.reduce((a,c)=>a+(c.endMs-c.startMs)/1000,0);
          await saveClip(o.name||'highlights',folderSub,u8,dur,aext);ok=1;
          for(const x of names.concat(['/o.'+X,'/list.txt']))try{await ff.deleteFile(x)}catch(e){}
        }else{
          for(let i=0;i<o.clips.length;i++){
            const c=o.clips[i];emit(i+1,c.name,i/n*100);
            progSink=p=>emit(i+1,c.name,(i+p)/n*100);
            try{
              const rc=await ff.exec(cutArgs(c.startMs/1000,c.endMs/1000,pi,'/o.'+X,!!aext));
              if(rc!==0)throw new Error('ffmpeg '+rc);
              const u8=await ff.readFile('/o.'+X);
              await saveClip(c.name,folderSub,u8,(c.endMs-c.startMs)/1000,aext);ok++;
            }catch(e){failed++;lastErr=e.message||String(e)}
            progSink=null;try{await ff.deleteFile('/o.'+X)}catch(e){}
          }
        }
      });
    });
    const st={state:'done',ok,failed,folder:(aext?'Music/Highlights28':'Movies/Highlights28')+(folderSub?'/'+folderSub:'')};
    lastExp=J(st);js('onExportProgress',st);
  }catch(e){
    const st={state:'error',error:e.message||String(e)};lastExp=J(st);js('onExportProgress',st);
  }finally{progSink=null;await wake(false)}
}

/* ---------- editor: zloženie videa + hudby + textov ---------- */
function composeFilters(o,P){
  /* P:{W,H,hasA:[bool],vi:[idx],mi:[idx],texts:[{h,y?}]}; vracia fázy ffmpegu */
  const W=P.W,H=P.H,st={seg:[],cat:null,fin:null};
  const ov=o.ov==null?1:o.ov;
  o.video.forEach((c,i)=>{
    const d=(c.endMs-c.startMs)/1000,vol=Math.max(0,c.vol*ov).toFixed(3);
    const a=['-ss',String(c.startMs/1000),'-t',String(d),'-i','/in/f'+P.vi[i]];
    if(!P.hasA[i])a.push('-f','lavfi','-t',String(d),'-i','anullsrc=r=44100:cl=stereo');
    a.push('-map','0:v:0','-map',P.hasA[i]?'0:a:0':'1:a:0',
      '-vf',`scale=${W}:${H}:force_original_aspect_ratio=decrease,pad=${W}:${H}:(ow-iw)/2:(oh-ih)/2,fps=30,format=yuv420p`,
      '-af',`aresample=44100,aformat=channel_layouts=stereo,volume=${vol}`,
      '-c:v','libx264','-preset','ultrafast','-crf','23','-c:a','aac','-b:a','160k','-shortest','/s'+i+'.mp4');
    st.seg.push(a);
  });
  st.cat=['-f','concat','-safe','0','-i','/list.txt','-c','copy','/cat.mp4'];
  const total=o.video.reduce((a,c)=>a+(c.endMs-c.startMs),0)/1000;
  if(!o.music.length&&!o.texts.length){st.final=null;return st}
  const a=['-i','/cat.mp4'],fc=[];
  o.music.forEach((m,j)=>a.push('-ss',String(m.startMs/1000),'-t',String((m.endMs-m.startMs)/1000),'-i','/in/f'+P.mi[j]));
  const base=1+o.music.length;
  o.texts.forEach((t,k)=>a.push('-loop','1','-t',String(total),'-i','/t'+k+'.png'));
  const aL=['[0:a]'];
  o.music.forEach((m,j)=>{
    const len=(m.endMs-m.startMs)/1000,fi=(m.fiMs||0)/1000,fo=(m.foMs||0)/1000;
    let f=`[${1+j}:a]aresample=44100,aformat=channel_layouts=stereo,volume=${Math.max(0,m.vol).toFixed(3)}`;
    if(fi>0)f+=`,afade=t=in:st=0:d=${fi}`;
    if(fo>0&&len>fo)f+=`,afade=t=out:st=${(len-fo).toFixed(3)}:d=${fo}`;
    f+=`,adelay=${m.offMs}|${m.offMs}[m${j}]`;fc.push(f);aL.push(`[m${j}]`);
  });
  let amap=['-map','0:a','-c:a','copy'];
  if(o.music.length){fc.push(`${aL.join('')}amix=inputs=${aL.length}:normalize=0:duration=first:dropout_transition=0[aout]`);amap=['-map','[aout]','-c:a','aac','-b:a','160k']}
  let vmap=['-map','0:v','-c:v','copy'],cur='0:v';
  if(o.texts.length){
    o.texts.forEach((t,k)=>{
      const y=t.pos==='top'?Math.round(H*.06):t.pos==='center'?`(H-h)/2`:`H-h-${Math.round(H*.06)}`;
      const s=(t.tMs/1000).toFixed(3),e=((t.tMs+t.dMs)/1000).toFixed(3);
      const lab=`[v${k}]`;
      fc.push(`[${cur}][${base+k}:v]overlay=x=(W-w)/2:y=${y}:enable='between(t,${s},${e})'${lab}`);cur=lab.slice(1,-1);
    });
    vmap=['-map','['+cur+']','-c:v','libx264','-preset','ultrafast','-crf','23','-pix_fmt','yuv420p'];
  }
  if(fc.length)a.push('-filter_complex',fc.join(';'));
  a.push(...vmap,...amap,'-t',String(total),'-movflags','+faststart','/o.mp4');
  st.final=a;return st;
}
function textPng(t,W,H){
  const fs=Math.max(12,Math.round(t.size*W/1280)),c=document.createElement('canvas'),g=c.getContext('2d');
  g.font=`800 ${fs}px sans-serif`;const maxW=W*.84,words=String(t.text).split(/\s+/),lines=[];let cur='';
  words.forEach(w=>{const tt=cur?cur+' '+w:w;if(g.measureText(tt).width>maxW&&cur){lines.push(cur);cur=w}else cur=tt});if(cur)lines.push(cur);
  const lh=Math.round(fs*1.2),pad=Math.round(fs*.3);c.width=W;c.height=lines.length*lh+pad*2;
  g.font=`800 ${fs}px sans-serif`;g.textAlign='center';g.textBaseline='middle';g.lineJoin='round';g.lineWidth=Math.max(2,fs*.14);g.strokeStyle='#000';g.fillStyle='#fff';
  lines.forEach((l,i)=>{const y=pad+lh*i+lh/2;g.strokeText(l,W/2,y);g.fillText(l,W/2,y)});
  return new Promise(res=>c.toBlob(b=>b.arrayBuffer().then(a=>res({u8:new Uint8Array(a),h:c.height})),'image/png'));
}
async function runCompose(o){
  const folderSub=safe(o.project||'');
  const emit=(pct)=>{const s={state:'running',i:1,n:1,name:o.name,pct:Math.round(pct)};lastExp=J(s);js('onExportProgress',s)};
  await wake(true);let ok=0,failed=0,lastErr='';
  try{
    const srcs=[];const idx=u=>{let i=srcs.indexOf(u);if(i<0){srcs.push(u);i=srcs.length-1}return i};
    const vi=o.video.map(c=>idx(c.uri)),mi=o.music.map(m=>idx(m.uri));
    const inFiles=srcs.map((u,i)=>{const f=files[u]||(clips.find(c=>c.uri===u)||{}).blob;if(!f)throw new Error('file not selected');return new File([f],'f'+i)});
    await queue(async()=>{
      const ff=await getFF();
      try{await ff.createDir('/in')}catch(e){}
      await ff.mount('WORKERFS',{files:inFiles},'/in');
      const made=[];
      try{
        const info=[];
        for(let i=0;i<srcs.length;i++){
          const log=[];logSink=log;try{await ff.exec(['-hide_banner','-i','/in/f'+i])}catch(e){}logSink=null;
          const tx=log.join('\n'),m=/Video:.*?\b(\d{2,5})x(\d{2,5})\b/.exec(tx);
          info.push({w:m?+m[1]:0,h:m?+m[2]:0,hasA:/Audio:/.test(tx)});
        }
        const f0=info[vi[0]];let W=f0.w||1280,H=f0.h||720;
        if(W>1920){H=Math.round(H*1920/W);W=1920}
        W-=W%2;H-=H%2;
        const texts=[];
        for(let k=0;k<o.texts.length;k++){const p=await textPng(o.texts[k],W,H);await ff.writeFile('/t'+k+'.png',p.u8);made.push('/t'+k+'.png')}
        const st=composeFilters(o,{W,H,hasA:vi.map(i=>info[i].hasA),vi,mi});
        const total=o.video.reduce((a,c)=>a+(c.endMs-c.startMs),0)/1000;
        const steps=st.seg.length+1+(st.final?1:0);let done=0;
        for(let i=0;i<st.seg.length;i++){
          progSink=p=>emit((done+p)/steps*95);
          const rc=await ff.exec(st.seg[i]);progSink=null;if(rc!==0)throw new Error('segment '+rc);done++;made.push('/s'+i+'.mp4');
        }
        await ff.writeFile('/list.txt',st.seg.map((x,i)=>"file '/s"+i+".mp4'").join('\n'));made.push('/list.txt');
        emit(done/steps*95);
        let rc=await ff.exec(st.cat);if(rc!==0)throw new Error('concat '+rc);done++;made.push('/cat.mp4');
        let out='/cat.mp4';
        if(st.final){progSink=p=>emit((done+p)/steps*95);rc=await ff.exec(st.final);progSink=null;if(rc!==0)throw new Error('mix '+rc);out='/o.mp4';made.push('/o.mp4')}
        const u8=await ff.readFile(out);
        await saveClip(o.name||'editor',folderSub,u8,total);ok=1;
        for(const x of made)try{await ff.deleteFile(x)}catch(e){}
      }finally{progSink=null;try{await ff.unmount('/in')}catch(e){}}
    });
  }catch(e){failed=1;lastErr=e.message||String(e)}
  finally{await wake(false)}
  const st=ok?{state:'done',ok,failed,folder:'Movies/Highlights28'+(folderSub?'/'+folderSub:'')}:{state:'error',error:lastErr};
  lastExp=J(st);js('onExportProgress',st);
}

/* ---------- úprava klipu ---------- */
async function runEdit(o){
  const src=clips.find(c=>c.uri===o.src);
  if(!src)return js('onEditDone',{ok:false,error:'clip missing'});
  await wake(true);
  try{
    const res=await queue(async()=>{
      const ff=await getFF();
      return withFile(ff,new File([src.blob],'src.mp4'),async()=>{
        const pi=await probe(ff);
        const s=o.start/1000,e=o.end/1000;
        progSink=p=>js('onEditProgress',Math.round(p*100));
        let rc;
        const z=o.zoom||1;
        if(!o.precise&&z<=1.001){
          rc=await ff.exec(cutArgs(s,e,pi,'/o.mp4'));
        }else{
          const a=['-ss',String(s),'-i','/in/src.mp4','-t',String(Math.max(.5,e-s))];
          if(z>1.001){
            const cx=Math.min(Math.max(o.cx,0),1).toFixed(4),cy=Math.min(Math.max(o.cy,0),1).toFixed(4),Z=z.toFixed(3);
            a.push('-vf',`crop=w='trunc(iw/${Z}/2)*2':h='trunc(ih/${Z}/2)*2':x='min(max(${cx}*iw-out_w/2,0),iw-out_w)':y='min(max(${cy}*ih-out_h/2,0),ih-out_h)',scale=trunc(iw*${Z}/2)*2:trunc(ih*${Z}/2)*2`);
          }
          a.push('-map','0:v:0?');if(pi.hasAudio)a.push('-map','0:a:0');
          a.push('-c:v','libx264','-preset','ultrafast','-crf','22','-pix_fmt','yuv420p','-c:a','aac','-b:a','128k','-movflags','+faststart','/o.mp4');
          rc=await ff.exec(a);
        }
        progSink=null;
        if(rc!==0)throw new Error('ffmpeg '+rc);
        const u8=await ff.readFile('/o.mp4');try{await ff.deleteFile('/o.mp4')}catch(e){}
        return u8;
      });
    });
    const rec=await saveClip(o.name||'klip_edit',o.folder||'',res,(o.end-o.start)/1000);
    js('onEditDone',{ok:true,uri:rec.uri,name:rec.name});
  }catch(e){js('onEditDone',{ok:false,error:e.message||String(e)})}
  finally{progSink=null;await wake(false)}
}

/* ---------- návrhy zo zvuku ---------- */
async function runAnalyze(uri){
  const file=files[uri];await wake(true);
  try{
    const raw=await queue(async()=>{
      const ff=await getFF();
      return withFile(ff,file,async()=>{
        progSink=p=>js('onAnalyzeProgress',Math.round(p*60));
        const rc=await ff.exec(['-i','/in/src.mp4','-map','0:a:0','-vn','-ac','1','-ar','16000','-f','s16le','/a.raw']);
        progSink=null;if(rc!==0)throw new Error('no audio');
        const u8=await ff.readFile('/a.raw');try{await ff.deleteFile('/a.raw')}catch(e){}
        return u8;
      });
    });
    const pcm=new Int16Array(raw.buffer,raw.byteOffset,Math.floor(raw.byteLength/2));
    const list=await analyze(pcm,p=>js('onAnalyzeProgress',60+Math.round(p*40)));
    js('onAnalyzeDone',list,null);
  }catch(e){console.error('analyze',e);js('onAnalyzeDone',null,(e&&e.message)||String(e))}
  finally{progSink=null;await wake(false)}
}
async function analyze(pcm,onP){
  const FRAME=512,BIN=0.5,fs=16000;
  const nF=Math.floor(pcm.length/FRAME);
  const maxBins=Math.ceil(pcm.length/fs/BIN)+20;
  const binRms=new Float64Array(maxBins),binCnt=new Int32Array(maxBins),binRatio=new Float64Array(maxBins),binRatioRms=new Float64Array(maxBins);
  const coeffs=[];for(let f=2000;f<=4800&&f<fs/2;f+=50)coeffs.push(2*Math.cos(2*Math.PI*f/fs));
  const fr=new Float64Array(FRAME);
  for(let k=0;k<nF;k++){
    let ss=0;
    for(let i=0;i<FRAME;i++){const v=pcm[k*FRAME+i]/32768;fr[i]=v;ss+=v*v}
    const rms=Math.sqrt(ss/FRAME);let best=0;
    if(rms>1e-4){
      for(let ci=0;ci<coeffs.length;ci++){
        const c=coeffs[ci];let s1=0,s2=0;
        for(let i=0;i<FRAME;i++){const s0=fr[i]+c*s1-s2;s2=s1;s1=s0}
        const r=(s1*s1+s2*s2-c*s1*s2)/((FRAME/2)*ss+1e-12);if(r>best)best=r;
      }
    }
    const t=(k*FRAME+FRAME/2)/fs;
    const b=Math.max(0,Math.min(maxBins-1,Math.floor(t/BIN)));
    binRms[b]+=rms;binCnt[b]++;if(best>binRatio[b]){binRatio[b]=best;binRatioRms[b]=rms}
    if(k%3000===2999){onP(k/nF);await new Promise(r=>setTimeout(r,0))}
  }
  let last=maxBins-1;while(last>0&&binCnt[last]===0)last--;
  const n=last+1,level=new Float64Array(n);
  for(let i=0;i<n;i++)level[i]=binCnt[i]?binRms[i]/binCnt[i]:0;
  const sorted=Array.from(level).filter(x=>x>0).sort((a,b)=>a-b);
  if(!sorted.length)return[];
  const median=Math.max(sorted[Math.floor(sorted.length/2)],1e-4);
  const cands=[];
  for(let i=0;i<n;i++){
    const loud=level[i]/median,wh=binRatio[i]>=0.15&&binRatioRms[i]>=1.5*median;
    if(wh)cands.push({t:i*BIN,score:2+loud,kind:'whistle'});else if(loud>=2.2)cands.push({t:i*BIN,score:loud,kind:'noise'});
  }
  const merged=[];
  for(const c of cands){const l=merged[merged.length-1];if(l&&c.t-l.t<15){if(c.score>l.score)merged[merged.length-1]=c}else merged.push(c)}
  return merged.sort((a,b)=>b.score-a.score).slice(0,60).sort((a,b)=>a.t-b.t)
    .map(c=>({t:Math.round(c.t*10)/10,score:Math.round(c.score*10)/10,kind:c.kind}));
}

/* ---------- výber súboru ---------- */
function pick(accept,cb){
  const i=document.createElement('input');i.type='file';i.accept=accept;i.style.cssText='position:fixed;left:-9999px;opacity:0';
  document.body.appendChild(i);
  i.addEventListener('change',()=>{const f=i.files&&i.files[0];i.remove();if(f)cb(f)});
  i.click();
}
function videoInfo(f){
  const uri='file:'+f.name+':'+f.size;files[uri]=f;
  if(curVideoUrl)try{URL.revokeObjectURL(curVideoUrl)}catch(e){}
  curVideoUrl=URL.createObjectURL(f);
  return{uri,name:f.name,src:curVideoUrl,mime:f.type||(audioExt(f)?'audio/'+audioExt(f):'video/mp4')};
}

/* ---------- most ---------- */
window.AndroidBridge={
  web:true,
  pickVideo(){pick('video/*,.mp4,.mov,.m4v',f=>js('onVideoPicked',videoInfo(f)))},
  pickAudio(){pick('audio/*,.mp3,.m4a,.aac,.wav,.ogg,.opus,.flac',f=>js('onVideoPicked',videoInfo(f)))},
  reopen(uri){const f=files[uri];return f?J(videoInfo(f)):''},
  getAppBuild(){return 'PWA'},
  vibrate(ms){try{navigator.vibrate&&navigator.vibrate(ms)}catch(e){}},
  exportStatus(){return lastExp},
  startExport(json){
    let o;try{o=JSON.parse(json)}catch(e){return 'bad json'}
    if(o.mode==='compose'){if(!o.video||!o.video.length)return 'no video';runCompose(o);return 'ok'}
    if(!files[o.src])return 'file not selected';
    runExport(o);return 'ok';
  },
  analyzeAudio(uri){if(!files[uri])return 'file not selected';runAnalyze(uri);return 'ok'},
  listClips(){return J(clips.map(c=>({uri:c.uri,name:c.name,folder:c.folder,size:c.size,dur:c.dur,ts:c.ts})))},
  src(uri){const c=clips.find(x=>x.uri===uri);return c?c.url:''},
  renameClip(uri,nn){
    const c=clips.find(x=>x.uri===uri);if(!c)return false;
    const nm=safe(nn);if(!nm)return false;
    c.name=nm+(/\.[A-Za-z0-9]+$/.exec(c.name)||['.mp4'])[0];const{url,uri:u,...rec}=c;dbPut(rec).catch(()=>{});return true;
  },
  deleteClip(uri){
    const i=clips.findIndex(x=>x.uri===uri);if(i<0)return false;
    const c=clips[i];clips.splice(i,1);try{URL.revokeObjectURL(c.url)}catch(e){}dbDel(c.id).catch(()=>{});return true;
  },
  shareUris(json){
    let list;try{list=JSON.parse(json)}catch(e){return}
    const fl=list.map(u=>clips.find(c=>c.uri===u)).filter(Boolean).map(c=>new File([c.blob],c.name,{type:'video/mp4'}));
    if(fl.length)shareFiles(fl);
  },
  editClip(json){
    let o;try{o=JSON.parse(json)}catch(e){return 'bad json'}
    runEdit(o);return 'ok';
  },
  saveFile(name,text){
    const f=new File([text],name,{type:'application/json'});
    shareFiles([f]).then(()=>js('onBackupSaved',true)).catch(()=>js('onBackupSaved',false));
  },
  pickBackup(){pick('application/json,.json',f=>f.text().then(t=>js('onBackupLoaded',t)).catch(()=>js('onBackupLoaded','')))},
  hasToken(){return false},lastCrash(){return ''},clearCrash(){},getAutoUpdate(){return false},setAutoUpdate(){},setToken(){},
  checkUpdate(){},installUpdate(){}
};

/* ---------- service worker + tip na inštaláciu ---------- */
if('serviceWorker' in navigator)navigator.serviceWorker.register('sw.js').catch(()=>{});
document.addEventListener('DOMContentLoaded',()=>{
  const ios=/iphone|ipad|ipod/i.test(navigator.userAgent)||(navigator.platform==='MacIntel'&&navigator.maxTouchPoints>1);
  const standalone=window.navigator.standalone||matchMedia('(display-mode: standalone)').matches;
  let seen=false;try{seen=localStorage.getItem('h28:a2hs')}catch(e){}
  if(ios&&!standalone&&!seen){
    const d=document.createElement('div');
    d.style.cssText='position:fixed;left:12px;right:12px;bottom:12px;z-index:200;background:#3a3834;color:#f1ede6;border:1px solid #57534b;border-radius:14px;padding:12px 14px;font:14px/1.4 system-ui;display:flex;gap:10px;align-items:center';
    d.innerHTML='<span style="flex:1">Pridaj na plochu: ikona <b>Zdieľať</b> → <b>Pridať na plochu</b>. Appka potom funguje ako samostatná a bez internetu.</span><button style="background:#e8e2d6;color:#23221f;border:0;border-radius:10px;padding:8px 12px;font-weight:700">OK</button>';
    d.querySelector('button').onclick=()=>{try{localStorage.setItem('h28:a2hs','1')}catch(e){}d.remove()};
    document.body.appendChild(d);
  }
});
})();
