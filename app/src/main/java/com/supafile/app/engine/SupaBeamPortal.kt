package com.supafile.app.engine

/**
 * Embedded HTML/CSS/JS web portal for SupaBeam browser transfers, adapting to light/dark
 * mode and downloading individual files directly without wrapping them in a `.zip`.
 */
object SupaBeamPortal {

    private fun esc(s: String): String = buildString(s.length + 16) {
        for (c in s) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(c)
            }
        }
    }

    fun buildAuthHtml(deviceLabel: String, clientIp: String): String = """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="color-scheme" content="light dark">
<link rel="icon" href="data:,"><title>${esc(deviceLabel)} · SupaBeam</title>
<style>
:root{color-scheme:light dark;--bg:#f6f8fb;--pan:#fff;--bd:rgba(15,23,42,.12);--tx:#0f172a;--mu:#64748b;--pri:#2563eb;--inp:#f1f5f9}
@media(prefers-color-scheme:dark){:root{--bg:#11151d;--pan:#181d27;--bd:rgba(255,255,255,.11);--tx:#f1f5f9;--mu:#94a3b8;--pri:#3b82f6;--inp:#11151d}}
*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;background:var(--bg);color:var(--tx);font:14px/1.5 system-ui,-apple-system,sans-serif;padding:20px}
.c{width:100%;max-width:340px;background:var(--pan);border:1px solid var(--bd);border-radius:16px;padding:24px 20px;text-align:center}
h1{font-size:18px;margin:0 0 6px}p{color:var(--mu);font-size:13px;margin:0 0 14px}
.w{background:var(--inp);border:1px solid var(--bd);border-radius:10px;padding:10px;font-size:13px;color:var(--mu)}
button{background:var(--pri);color:#fff;border:0;border-radius:10px;padding:9px 16px;font:600 13.5px inherit;cursor:pointer;margin-top:12px;display:none}
</style></head><body><div class="c">
  <h1>${esc(deviceLabel)}</h1>
  <p>Tap <b>Approve</b> on ${esc(deviceLabel)} to allow <b>${esc(clientIp)}</b>.</p>
  <div class="w" id="st">Waiting for approval…</div>
  <button id="re" onclick="req()">Request again</button>
</div><script>
const st=document.getElementById('st'),re=document.getElementById('re');
async function req(){
  re.style.display='none';st.textContent='Waiting for approval…';
  try{
    const r=await fetch('/api/auth-request',{method:'POST'});
    if(r.status===204){location.replace('/');return;}
    if(!r.ok)throw 0;
    const id=(await r.text()).trim();
    while(id){
      await new Promise(x=>setTimeout(x,900));
      const p=await fetch('/api/auth-poll?req='+encodeURIComponent(id));
      if(p.status===200){location.replace('/');return;}
      if(p.status===403){st.textContent='Declined on phone';re.style.display='inline-block';return;}
    }
  }catch(_){st.textContent='Connection lost';re.style.display='inline-block';}
}
req();
</script></body></html>"""

    fun buildWorkspaceHtml(deviceLabel: String): String = """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="color-scheme" content="light dark">
<link rel="icon" href="data:,"><title>${esc(deviceLabel)} · SupaBeam</title>
<style>
:root{color-scheme:light dark;--bg:#f6f8fb;--pan:#fff;--card:#f1f5f9;--hov:rgba(15,23,42,.04);--bd:rgba(15,23,42,.09);--bd2:rgba(15,23,42,.2);--tx:#0f172a;--mu:#64748b;--pri:#2563eb;--priBg:rgba(37,99,235,.1);--ok:#059669;--warn:#d97706}
@media(prefers-color-scheme:dark){:root{--bg:#11151d;--pan:#171c26;--card:#1e2431;--hov:rgba(255,255,255,.05);--bd:rgba(255,255,255,.09);--bd2:rgba(255,255,255,.18);--tx:#f1f5f9;--mu:#8b98ad;--pri:#3b82f6;--priBg:rgba(59,130,246,.15);--ok:#10b981;--warn:#f59e0b}}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
body{margin:0;background:var(--bg);color:var(--tx);font:14px/1.45 system-ui,-apple-system,sans-serif;min-height:100vh}
button,input{font:inherit;color:inherit}
svg{width:17px;height:17px;stroke:currentColor;fill:none;stroke-width:1.9;stroke-linecap:round;stroke-linejoin:round;flex-shrink:0}
header{background:var(--pan);border-bottom:1px solid var(--bd);position:sticky;top:0;z-index:20}
.load{height:2px;background:var(--pri);opacity:0;transition:opacity .15s}.load.on{opacity:1}
.row-in{max-width:920px;margin:0 auto;display:flex;align-items:center;gap:8px;padding:10px 14px}
.nav{border-top:1px solid var(--bd);padding-top:7px;padding-bottom:7px}
.brand{display:flex;align-items:center;gap:8px;font-weight:700;font-size:15px;min-width:0}
#devNm{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.dot{width:8px;height:8px;border-radius:50%;background:var(--ok);flex-shrink:0}.dot.off{background:var(--warn)}
.srch{position:relative;flex:1;min-width:86px;max-width:300px;margin-left:auto}
.srch>svg{position:absolute;left:10px;top:50%;transform:translateY(-50%);width:15px;height:15px;color:var(--mu);pointer-events:none}
.srch input{width:100%;background:var(--card);border:1px solid transparent;border-radius:9px;padding:6.5px 28px 6.5px 31px;font-size:13.5px;outline:none}
.srch input::-webkit-search-cancel-button{-webkit-appearance:none;display:none}
.srch input:focus{border-color:var(--pri);background:var(--pan)}
.sclr{position:absolute;right:4px;top:50%;transform:translateY(-50%);border:0;background:none;color:var(--mu);padding:3px;cursor:pointer;display:none}
.sclr.on{display:flex}
.btn{display:inline-flex;align-items:center;gap:6px;background:var(--card);border:1px solid var(--bd);color:var(--tx);padding:6.5px 12px;border-radius:9px;font-size:13px;font-weight:600;cursor:pointer;text-decoration:none;white-space:nowrap}
.btn:hover:not(:disabled){border-color:var(--bd2);background:var(--hov)}
.btn:disabled{opacity:.35;cursor:default;background:none}
.pri{background:var(--pri);border-color:var(--pri);color:#fff}.pri:hover:not(:disabled){filter:brightness(.94);background:var(--pri);border-color:var(--pri)}
.icb{display:inline-flex;align-items:center;justify-content:center;width:34px;height:34px;border-radius:9px;border:1px solid var(--bd);background:none;color:var(--mu);cursor:pointer;text-decoration:none;flex-shrink:0}
.icb:hover{background:var(--hov);color:var(--tx);border-color:var(--bd2)}
.crumbs{display:flex;align-items:center;gap:2px;flex:1;min-width:0;overflow-x:auto;white-space:nowrap;font-size:13.5px;scrollbar-width:none}
.crumbs::-webkit-scrollbar{display:none}
.crumbs button{background:none;border:0;color:var(--mu);cursor:pointer;padding:4px 6px;border-radius:6px}
.crumbs button:hover{background:var(--hov);color:var(--tx)}
.crumbs b{padding:4px 6px;font-weight:650}
.ban{display:none;border-bottom:1px solid var(--bd);background:var(--pan);font-size:12.5px}
.ban.on{display:block}.ban.warn{background:rgba(245,158,11,.13)}
.pbar{flex:1;height:6px;background:var(--card);border-radius:99px;overflow:hidden}.pbar>i{display:block;height:100%;width:0;background:var(--pri);transition:width .28s cubic-bezier(.22,.61,.36,1)}
.pbar.ind>i{width:38%;transition:none;animation:pbarSlide 1.15s cubic-bezier(.4,0,.2,1) infinite}
@keyframes pbarSlide{0%{transform:translateX(-105%)}100%{transform:translateX(275%)}}
main{max-width:920px;margin:0 auto;padding:14px 14px 86px}
.beam{display:none;align-items:center;justify-content:space-between;gap:12px;background:var(--pan);border:1px solid var(--bd);border-radius:13px;padding:13px 15px;margin-bottom:12px;flex-wrap:wrap}
.beam.on{display:flex}
.list{background:var(--pan);border:1px solid var(--bd);border-radius:13px;overflow:hidden}
.it{display:flex;align-items:center;gap:10px;padding:9px 12px 9px 8px;border-bottom:1px solid var(--bd);cursor:pointer;user-select:none}
.it:last-child{border-bottom:0}.it:hover{background:var(--hov)}.it.selr{background:var(--priBg)}
.ck{width:36px;height:36px;border:0;background:none;padding:0;display:inline-flex;align-items:center;justify-content:center;cursor:pointer;flex-shrink:0}
.ck i{width:20px;height:20px;border-radius:50%;border:1.8px solid var(--bd2);display:inline-flex;align-items:center;justify-content:center;color:#fff;opacity:.88}
.it:hover .ck i,body.sel .ck i{opacity:1}
.ck svg{width:12px;height:12px;stroke-width:2.8;opacity:0}
.selr .ck i{background:var(--pri);border-color:var(--pri);opacity:1}.selr .ck svg{opacity:1}
.th{width:38px;height:38px;border-radius:8px;background:var(--card);display:flex;align-items:center;justify-content:center;color:var(--mu);flex-shrink:0;overflow:hidden;position:relative}
.th.dir{color:var(--pri);background:var(--priBg)}.th img{width:100%;height:100%;object-fit:cover}
.vb{position:absolute;right:3px;bottom:3px;width:15px;height:15px;border-radius:50%;background:rgba(0,0,0,.75);display:flex;align-items:center;justify-content:center}
.vb svg{width:8px;height:8px;fill:#fff;stroke:none}
.inf{flex:1;min-width:0}.nm{font-weight:550;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}.mt{font-size:12px;color:var(--mu)}
body.sel .dl{opacity:.3;pointer-events:none}
.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(150px,1fr));gap:10px}
.gc{background:var(--pan);border:1px solid var(--bd);border-radius:12px;overflow:hidden;cursor:pointer;position:relative;user-select:none}
.gc.selr{border-color:var(--pri);box-shadow:0 0 0 1px var(--pri)}
.gc .th{width:100%;height:116px;border-radius:0}.gc .th svg{width:28px;height:28px}.gc .vb{width:22px;height:22px;right:6px;bottom:6px}
.gc .ck{position:absolute;top:4px;left:4px;z-index:2}.gc .ck i{background:rgba(0,0,0,.45);border-color:rgba(255,255,255,.75);opacity:.9}
.gc.selr .ck i{background:var(--pri);border-color:var(--pri)}
.gc .dl{position:absolute;top:6px;right:6px;z-index:2;width:28px;height:28px;background:var(--pan)}
.gc .inf{padding:8px 10px}.gc .nm{font-size:12.5px}
.fbar{position:fixed;left:50%;bottom:16px;transform:translateX(-50%);background:var(--pan);border:1px solid var(--bd2);border-radius:99px;padding:6px 10px 6px 14px;box-shadow:0 10px 28px rgba(0,0,0,.35);display:none;align-items:center;gap:7px;z-index:30;max-width:calc(100vw - 20px)}
.fbar.on{display:flex}
.toast{position:fixed;left:50%;bottom:18px;transform:translateX(-50%);background:var(--pan);border:1px solid var(--bd2);box-shadow:0 8px 24px rgba(0,0,0,.22);padding:9px 16px;border-radius:18px;font-size:13.5px;font-weight:600;max-width:calc(100vw - 24px);text-align:center;display:none;z-index:35}
.toast.on{display:block}body.sel .toast{bottom:66px}
.empty{text-align:center;color:var(--mu);padding:48px 16px;background:var(--pan);border:1px solid var(--bd);border-radius:13px}
.drop{position:fixed;inset:10px;border-radius:16px;background:rgba(11,13,18,.8);border:2px dashed var(--pri);z-index:70;display:none;place-items:center;pointer-events:none;color:#fff;font-weight:650}
.drop.on{display:grid}
.mod{position:fixed;inset:0;background:rgba(5,8,14,.86);display:none;place-items:center;z-index:50;padding:12px}
.mod.on{display:grid}
.mbox{background:var(--pan);border:1px solid var(--bd2);border-radius:14px;width:100%;max-width:860px;max-height:90vh;display:flex;flex-direction:column;overflow:hidden}
.mbd{flex:1;overflow:auto;display:grid;place-items:center;background:var(--card);min-height:240px}
.mbd img,.mbd video{max-width:100%;max-height:75vh}
@media(max-width:600px){.brand{max-width:35%}.srch{max-width:none}}
</style></head><body>
<div class="drop" id="dropOv">Drop files or folders to upload</div>

<header>
  <div class="row-in">
    <div class="brand"><span class="dot" id="dot"></span><span id="devNm">${esc(deviceLabel)}</span></div>
    <div class="srch" id="srchBox">
      <svg viewBox="0 0 24 24"><circle cx="11" cy="11" r="7"/><path d="m20 20-3.5-3.5"/></svg>
      <input id="q" type="search" placeholder="Search…" autocomplete="off">
      <button class="sclr" id="qClr" type="button" onclick="clrSearch()"><svg viewBox="0 0 24 24" style="width:14px;height:14px"><path d="M18 6 6 18M6 6l12 12"/></svg></button>
    </div>
    <label class="btn pri" id="upBtn">
      <svg viewBox="0 0 24 24"><path d="M12 16V4m0 0-4 4m4-4 4 4M4 17v2a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-2"/></svg>
      Upload<input id="fi" type="file" multiple hidden>
    </label>
  </div>
  <div class="row-in nav">
    <button class="btn" id="backBtn" onclick="goBack()" disabled>
      <svg viewBox="0 0 24 24" style="width:15px;height:15px"><path d="M19 12H5M11 18l-6-6 6-6"/></svg>Back
    </button>
    <div class="crumbs" id="crumbs"></div>
    <button class="btn" id="allBtn" style="padding:5px 10px;font-size:12.5px;display:none" onclick="selAll()">Select all</button>
    <button class="icb" id="viewBtn" onclick="CUR.grid=!CUR.grid;syncView();render()" title="Grid / List"></button>
  </div>
  <div class="load" id="loadBar"></div>
</header>

<div class="ban warn" id="offBan"><div class="row-in" style="padding:7px 14px">Disconnected from phone — waiting to reconnect…</div></div>
<div class="ban" id="progBan"><div class="row-in" style="padding:7px 14px">
  <span id="progTxt" style="font-weight:600">Transferring…</span>
  <div class="pbar"><i id="progFill"></i></div>
  <button class="btn" style="padding:3px 9px;font-size:12px" onclick="cancelJob()">Cancel</button>
</div></div>

<main>
  <div class="beam" id="beamBar">
    <div><b id="beamT" style="display:block"></b><span id="beamS" style="font-size:12.5px;color:var(--mu)"></span></div>
    <button class="btn pri" id="beamDl" onclick="dlPaths([CUR.val||'sel'])">Download All</button>
  </div>
  <div id="host"></div>
</main>

<div class="fbar" id="selBar">
  <span id="selTxt" style="font-weight:650;font-size:13px"></span>
  <button class="btn pri" style="padding:5px 14px" onclick="dlPaths(Array.from(CUR.sel))">Download</button>
  <button class="btn" style="padding:5px 11px;font-size:12.5px" onclick="clrSel()">Clear selection</button>
</div>
<div class="toast" id="toast"></div>

<div class="mod" id="mod" onclick="if(event.target===this)closeMod()">
  <div class="mbox">
    <div class="row-in" style="width:100%;border-bottom:1px solid var(--bd)">
      <b id="modT" style="flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap"></b>
      <button class="icb" id="prevB" onclick="step(-1)"><svg viewBox="0 0 24 24"><path d="m15 18-6-6 6-6"/></svg></button>
      <button class="icb" id="nextB" onclick="step(1)"><svg viewBox="0 0 24 24"><path d="m9 18 6-6-6-6"/></svg></button>
      <a class="btn pri" id="modDl" href="#" download>Download</a>
      <button class="icb" onclick="closeMod()"><svg viewBox="0 0 24 24"><path d="M18 6 6 18M6 6l12 12"/></svg></button>
    </div>
    <div class="mbd" id="modB"></div>
  </div>
</div>

<script>
const S=d=>'<svg viewBox="0 0 24 24">'+d+'</svg>',IC={
  dir:S('<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>'),
  img:S('<rect x="3" y="4" width="18" height="16" rx="2"/><circle cx="8.5" cy="9.5" r="1.5"/><path d="m21 15-5-5L5 20"/>'),
  vid:S('<rect x="3" y="5" width="18" height="14" rx="2"/><polygon points="10 9 15 12 10 15 10 9"/>'),
  aud:S('<path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/>'),
  doc:S('<path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6"/>'),
  dl:S('<path d="M12 4v12m0 0-4-4m4 4 4-4M4 19h16"/>'),
  chev:S('<path d="m9 18 6-6-6-6"/>'),
  chk:S('<path d="M20 6 9 17l-5-5"/>'),
  play:S('<polygon points="8 5 19 12 8 19 8 5"/>'),
  grid:S('<rect x="3" y="3" width="7" height="7" rx="1"/><rect x="14" y="3" width="7" height="7" rx="1"/><rect x="3" y="14" width="7" height="7" rx="1"/><rect x="14" y="14" width="7" height="7" rx="1"/>'),
  list:S('<path d="M8 6h13M8 12h13M8 18h13M3 6h.01M3 12h.01M3 18h.01"/>')
};

const $=id=>document.getElementById(id),SCROLL=new Map();
let ST={mode:'drive',scopeSig:'',roots:[],writable:true,defaultPath:'vol0'},
    CUR={mode:'path',val:'',lastPath:'',crumbs:[],items:[],sel:new Set(),lastIdx:-1,grid:false,mIdx:-1,pop:false},
    navCtl=null,loadT=null,srchT=null,toastT=null,fails=0,off=false,upQ=[],upRun=false,upXhrs=new Set(),jobAbort=false,dlRun=false;

const esc=s=>String(s).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const sz=b=>{if(!b||b<1024)return(b||0)+' B';const u=['KB','MB','GB','TB'];let i=-1,v=b;do{v/=1024;i++;}while(v>=1024&&i<3);return(v>=100?v.toFixed(0):v.toFixed(1))+' '+u[i];};
const dt=m=>m?new Date(m).toLocaleDateString(undefined,{month:'short',day:'numeric',year:'numeric'}):'';
let rawUrl=(p,dl,nm)=>'/api/raw?p='+encodeURIComponent(p)+(dl?'&dl=1':'')+(nm?'&name='+encodeURIComponent(nm):'');
let wakeLk=null;
async function syncWake(){
  if(upRun||dlRun){
    if(!wakeLk&&navigator.wakeLock)try{wakeLk=await navigator.wakeLock.request('screen');wakeLk.addEventListener('release',()=>{wakeLk=null;});}catch(_){}
  }else if(wakeLk){try{await wakeLk.release();}catch(_){}wakeLk=null;}
}
document.addEventListener('visibilitychange',()=>{if(!document.hidden&&(upRun||dlRun))syncWake();});
let thumbUrl=it=>'/api/thumb?p='+encodeURIComponent(it.p)+'&m='+it.mtime;
const ico=k=>IC[k]||IC.doc;
function toast(m){const t=$('toast');t.textContent=m;t.classList.add('on');clearTimeout(toastT);toastT=setTimeout(()=>t.classList.remove('on'),3400);}
function setOff(v){if(off===v)return;off=v;$('dot').classList.toggle('off',v);$('offBan').classList.toggle('on',v);}
function syncView(){$('viewBtn').innerHTML=CUR.grid?IC.list:IC.grid;}
function thErr(im,k){if(im.parentElement)im.parentElement.innerHTML=ico(k);}

async function apiJson(url,opts){
  if(!opts){if(navCtl)navCtl.abort();navCtl=new AbortController();}
  const sig=opts?undefined:navCtl.signal;
  clearTimeout(loadT);loadT=setTimeout(()=>$('loadBar').classList.add('on'),150);
  try{
    const r=await fetch(url,opts||{signal:sig});
    if(r.status===401||r.status===403){location.reload();return null;}
    if(!r.ok)throw 0;
    setOff(false);fails=0;
    return await r.json();
  }catch(e){
    if(e&&e.name==='AbortError')return null;
    setOff(true);return null;
  }finally{clearTimeout(loadT);$('loadBar').classList.remove('on');}
}

async function boot(){
  syncView();
  const d=await apiJson('/api/bootstrap');if(!d)return;
  ST=d;
  $('devNm').textContent=(ST.lockedToScope&&ST.roots[0])?ST.roots[0].label:(ST.device||'SupaBeam');
  const beam=ST.mode==='beam';
  $('srchBox').style.display=beam?'none':'';
  $('beamBar').classList.toggle('on',beam);
  $('upBtn').style.display=ST.writable?'':'none';
  await openPath(ST.defaultPath||(ST.roots[0]?ST.roots[0].id:'vol0'),true,false);
}

function pushHist(mode,val,rep){
  if(CUR.pop)return;
  try{const s={mode,val};if(rep)history.replaceState(s,'');else if(!history.state||history.state.mode!==mode||history.state.val!==val)history.pushState(s,'');}catch(_){}
}
window.onpopstate=e=>{
  if(!e.state)return;CUR.pop=true;
  const p=e.state.mode==='search'?runSearch(e.state.val,true):openPath(e.state.val,true,true);
  p.finally(()=>{CUR.pop=false;});
};

const canBack=()=>(CUR.mode==='path'&&CUR.crumbs.length>1)||CUR.mode==='search';
function goBack(){
  if(CUR.mode==='search'){clrSearch();return;}
  const prev=CUR.crumbs[CUR.crumbs.length-2];
  openPath((prev&&prev.p)||ST.defaultPath||'vol0',false,true);
}

function sortItems(a){
  return(a||[]).slice().sort((x,y)=>x.isDir!==y.isDir?(x.isDir?-1:1):x.isDir?x.name.localeCompare(y.name,undefined,{numeric:true}):(y.mtime-x.mtime)||x.name.localeCompare(y.name));
}

async function openPath(p,rep,keepScroll){
  if(CUR.val)SCROLL.set(CUR.mode+':'+CUR.val,scrollY||0);
  const d=await apiJson('/api/list?p='+encodeURIComponent(p));if(!d)return;
  if(d.scopeSig&&ST.scopeSig&&d.scopeSig!==ST.scopeSig){await boot();return;}
  ST.scopeSig=d.scopeSig||ST.scopeSig;ST.writable=!!d.writable;
  $('upBtn').style.display=ST.writable?'':'none';
  CUR.mode='path';CUR.val=CUR.lastPath=p;CUR.sel.clear();CUR.lastIdx=-1;
  $('q').value='';$('qClr').classList.remove('on');
  CUR.items=sortItems(d.items);
  setCrumbs(d.crumbs||[]);
  pushHist('path',p,rep);
  $('backBtn').disabled=!canBack();
  if(ST.mode==='beam'){
    const n=ST.beamedCount||CUR.items.length;
    $('beamT').textContent=(n===1?'1 item':n+' items')+' beamed to you';
    $('beamS').textContent=(ST.beamedBytes?sz(ST.beamedBytes)+' · ':'')+'Direct Wi-Fi transfer';
    $('beamDl').textContent=(CUR.items.length===1&&!CUR.items[0].isDir)?'Download':'Download All';
  }
  render();
  scrollTo(0,keepScroll?(SCROLL.get('path:'+p)||0):0);
}

function clrSearch(){$('q').value='';$('qClr').classList.remove('on');openPath(CUR.lastPath||ST.defaultPath||'vol0',false,true);}
async function runSearch(q,rep){
  $('qClr').classList.toggle('on',!!q);
  if(!q){if(CUR.mode==='search')clrSearch();return;}
  if(CUR.mode==='path'&&CUR.val)SCROLL.set('path:'+CUR.val,scrollY||0);
  const d=await apiJson('/api/search?q='+encodeURIComponent(q));if(!d)return;
  CUR.mode='search';CUR.val=q;CUR.sel.clear();CUR.lastIdx=-1;
  CUR.items=sortItems(d.items);
  setCrumbs([{label:'Search "'+q+'" ('+CUR.items.length+')',p:''}]);
  pushHist('search',q,rep);
  $('backBtn').disabled=false;
  render();scrollTo(0,0);
}

function setCrumbs(list){
  CUR.crumbs=list;
  $('crumbs').innerHTML=list.map((c,i)=>(i?'<span style="opacity:.4">›</span>':'')+(c.p?'<button onclick="openPath(CUR.crumbs['+i+'].p,false,true)">'+esc(c.label)+'</button>':'<b>'+esc(c.label)+'</b>')).join('');
}

function render(){
  syncSel();
  const h=$('host');
  if(!CUR.items.length){h.innerHTML='<div class="empty">'+(CUR.mode==='search'?'No matching files':'This folder is empty')+'</div>';return;}
  h.innerHTML='<div class="'+(CUR.grid?'grid':'list')+'">'+CUR.items.map((it,i)=>{
    const on=CUR.sel.has(it.p)?' selr':'',
          th=(it.kind==='img'||it.kind==='vid')?'<img loading="lazy" src="'+esc(thumbUrl(it))+'" alt="" onerror="thErr(this,\''+it.kind+'\')">'+(it.kind==='vid'?'<span class="vb">'+IC.play+'</span>':''):(it.isDir?IC.dir:ico(it.kind)),
          dl=it.isDir?(CUR.grid?'':'<span style="opacity:.45;display:flex">'+IC.chev+'</span>'):'<a class="icb dl" href="'+esc(rawUrl(it.p,true))+'" download onclick="event.stopPropagation()" title="Download">'+IC.dl+'</a>';
    return '<div class="'+(CUR.grid?'gc':'it')+on+'" data-i="'+i+'" onclick="tap(event,'+i+')">'
      +'<button type="button" class="ck" onclick="tog(event,'+i+')" aria-label="Select"><i>'+IC.chk+'</i></button>'
      +'<div class="th'+(it.isDir?' dir':'')+'">'+th+'</div>'
      +'<div class="inf"><div class="nm" title="'+esc(it.name)+'">'+esc(it.name)+'</div><div class="mt">'+(it.isDir?'Folder':sz(it.size))+(!CUR.grid&&it.mtime?' · '+dt(it.mtime):'')+'</div></div>'
      +dl+'</div>';
  }).join('')+'</div>';
}

function applyRowSel(i){
  const el=document.querySelector('[data-i="'+i+'"]'),it=CUR.items[i];
  if(el&&it)el.classList.toggle('selr',CUR.sel.has(it.p));
}
function tog(e,i){
  if(e)e.stopPropagation();
  const it=CUR.items[i];if(!it)return;
  const add=!CUR.sel.has(it.p);
  if(e&&e.shiftKey&&CUR.lastIdx>=0){
    for(let k=Math.min(CUR.lastIdx,i),m=Math.max(CUR.lastIdx,i);k<=m;k++){
      add?CUR.sel.add(CUR.items[k].p):CUR.sel.delete(CUR.items[k].p);applyRowSel(k);
    }
  }else{add?CUR.sel.add(it.p):CUR.sel.delete(it.p);applyRowSel(i);}
  CUR.lastIdx=i;syncSel();
}
function selAll(){CUR.items.forEach((it,i)=>{CUR.sel.add(it.p);applyRowSel(i);});syncSel();}
function clrSel(){CUR.sel.clear();CUR.lastIdx=-1;document.querySelectorAll('.selr').forEach(el=>el.classList.remove('selr'));syncSel();}
function syncSel(){
  const n=CUR.sel.size,tot=CUR.items.length,ab=$('allBtn');
  document.body.classList.toggle('sel',n>0);
  $('selBar').classList.toggle('on',n>0);
  if(n)$('selTxt').textContent=n+' selected';
  ab.style.display=(ST.mode!=='beam'&&tot>0&&n<tot)?'':'none';
}

// ---- Zero-.zip Direct File Queue ----
function triggerRawDl(vp,viaFrame,dlNm){
  const u=rawUrl(vp,true,dlNm);
  if(viaFrame){
    const f=document.createElement('iframe');
    f.hidden=true;f.src=u;
    document.body.appendChild(f);setTimeout(()=>f.remove(),60000);
    return;
  }
  const a=document.createElement('a');
  a.href=u;a.download='';a.style.display='none';
  document.body.appendChild(a);a.click();setTimeout(()=>a.remove(),2000);
}

function handoffDl(p,viaFrame,dlNm){
  if(dlRun)return;
  dlRun=true;syncWake();
  const ban=$('progBan'),bar=ban.querySelector('.pbar');
  $('progFill').style.width='';
  $('progTxt').textContent='Sending to browser…';
  bar.classList.add('ind');
  ban.classList.add('on');
  let settled=false,t=0;
  const done=()=>{
    if(settled)return;
    settled=true;clearTimeout(t);
    window.removeEventListener('focus',done);
    bar.classList.remove('ind');ban.classList.remove('on');
    dlRun=false;syncWake();
  };
  t=setTimeout(done,4000);
  window.addEventListener('focus',done);
  triggerRawDl(p,viaFrame,dlNm);
}

async function dlPaths(paths){
  if(!paths||!paths.length||dlRun)return;
  if(paths.length===1){
    const m=CUR.items.find(x=>x.p===paths[0]);
    if(m&&!m.isDir){handoffDl(paths[0],false,'');return;}
  }
  const mf=await apiJson('/api/manifest',{method:'POST',body:paths.join('\n')});
  const files=(mf&&mf.files)||[];
  if(!files.length){toast('No files inside selection');return;}
  if(files.length===1){handoffDl(files[0].p,false,'');return;}
  dlRun=true;jobAbort=false;syncWake();
  $('progBan').querySelector('.pbar').classList.remove('ind');
  $('progBan').classList.add('on');
  const seen=new Set();
  const sizes=files.map(f=>Math.max(0,f.size||0));
  const totalBytes=sizes.reduce((a,b)=>a+b,0);
  let queuedBytes=0;
  function paintDl(done){
    const pct=totalBytes>0
      ?Math.min(95,Math.round((queuedBytes*100)/totalBytes))
      :Math.min(95,Math.round((done*100)/files.length));
    $('progFill').style.width=pct+'%';
    $('progTxt').textContent='Downloading '+Math.min(files.length,done+1)+' of '+files.length+(totalBytes>0?' · '+sz(totalBytes):'');
  }
  try{
    paintDl(0);
    for(let i=0;i<files.length&&!jobAbort;i++){
      const rel=(files[i].rel||'').replace(/\\/g,'/');
      const leaf=(rel.includes('/')?rel.slice(rel.lastIndexOf('/')+1):rel)||'file';
      const k=leaf.toLowerCase(),dlNm=seen.has(k)?rel.replace(/\//g,'_'):'';
      seen.add(k);
      triggerRawDl(files[i].p,true,dlNm);
      queuedBytes+=sizes[i];
      paintDl(i+1);
      if(i+1<files.length)await new Promise(r=>setTimeout(r,450));
    }
    if(!jobAbort){
      $('progFill').style.width='100%';
      $('progTxt').textContent='Queued '+files.length+' files'+(totalBytes>0?' · '+sz(totalBytes):'');
      await new Promise(r=>setTimeout(r,700));
    }
  }finally{
    dlRun=false;syncWake();$('progBan').classList.remove('on');
  }
  if(!jobAbort)toast('Downloading '+files.length+' files');
}

function cancelJob(){
  jobAbort=true;upQ.length=0;
  upXhrs.forEach(x=>{try{x.abort();}catch(_){}});upXhrs.clear();
  if(!upRun&&!dlRun)$('progBan').classList.remove('on');
}

function tap(e,i){
  if(CUR.sel.size>0||(e&&(e.metaKey||e.ctrlKey||e.shiftKey))){tog(e,i);return;}
  const it=CUR.items[i];if(!it)return;
  if(it.isDir){openPath(it.p,false,false);return;}
  if(it.kind==='img'||it.kind==='vid'||it.kind==='aud'||it.kind==='pdf'){preview(i);return;}
  handoffDl(it.p,false,'');
}

function preview(i){
  const it=CUR.items[i];if(!it)return;CUR.mIdx=i;
  $('modT').textContent=it.name;$('modDl').href=rawUrl(it.p,true);$('modDl').onclick=e=>{e.preventDefault();handoffDl(it.p,false,'');};
  const mult=CUR.items.filter(x=>x.kind==='img'||x.kind==='vid'||x.kind==='aud').length>1&&(it.kind!=='pdf');
  $('prevB').style.display=$('nextB').style.display=mult?'':'none';
  const u=esc(rawUrl(it.p,false)),b=$('modB');
  b.innerHTML=it.kind==='img'?'<img src="'+u+'" alt="">':it.kind==='vid'?'<video src="'+u+'" controls autoplay playsinline></video>':it.kind==='aud'?'<audio src="'+u+'" controls autoplay style="width:84%"></audio>':'<iframe src="'+u+'" style="width:100%;height:75vh;border:0;background:#fff"></iframe>';
  document.body.style.overflow='hidden';$('mod').classList.add('on');
}
function step(d){
  const m=CUR.items.map((it,i)=>({it,i})).filter(x=>x.it.kind==='img'||x.it.kind==='vid'||x.it.kind==='aud');
  if(m.length<2)return;
  const p=m.findIndex(x=>x.i===CUR.mIdx);
  preview(m[(p+d+m.length)%m.length].i);
}
function closeMod(){$('mod').classList.remove('on');$('modB').innerHTML='';document.body.style.overflow='';CUR.mIdx=-1;}

let tx=0,ty=0;
$('modB').addEventListener('touchstart',e=>{if(e.touches.length===1){tx=e.touches[0].clientX;ty=e.touches[0].clientY;}},{passive:true});
$('modB').addEventListener('touchend',e=>{
  if(!tx||!e.changedTouches.length)return;
  const dx=e.changedTouches[0].clientX-tx,dy=e.changedTouches[0].clientY-ty;tx=ty=0;
  if(Math.abs(dx)>48&&Math.abs(dx)>Math.abs(dy)*1.3)step(dx<0?1:-1);
},{passive:true});

$('q').oninput=e=>{$('qClr').classList.toggle('on',!!e.target.value);clearTimeout(srchT);const v=e.target.value.trim();srchT=setTimeout(()=>runSearch(v),200);};
window.onkeydown=e=>{
  const inInp=document.activeElement&&document.activeElement.tagName==='INPUT';
  if($('mod').classList.contains('on')){if(e.key==='Escape')closeMod();else if(e.key==='ArrowLeft')step(-1);else if(e.key==='ArrowRight')step(1);return;}
  if(e.key==='Escape'&&CUR.sel.size){clrSel();return;}
  if(!inInp&&(e.key==='Backspace'||(e.altKey&&e.key==='ArrowLeft'))&&canBack()){e.preventDefault();goBack();}
};

// ---- Reliable Sequential Upload Queue (status-checked + 1x retry + folder drop) ----
$('fi').onchange=e=>{addFiles(e.target.files);e.target.value='';};
let dd=0;
window.ondragenter=e=>{if(ST.writable&&e.dataTransfer&&Array.from(e.dataTransfer.types||[]).includes('Files')){e.preventDefault();dd++;$('dropOv').classList.add('on');}};
window.ondragover=e=>{if(ST.writable)e.preventDefault();};
window.ondragleave=()=>{if(!--dd||dd<0){dd=0;$('dropOv').classList.remove('on');}};
window.ondrop=async e=>{
  if(!ST.writable)return;e.preventDefault();dd=0;$('dropOv').classList.remove('on');
  const dt=e.dataTransfer;if(!dt)return;
  if(dt.items&&dt.items[0]&&dt.items[0].webkitGetAsEntry){
    const out=[],ents=[];for(let i=0;i<dt.items.length;i++){const en=dt.items[i].webkitGetAsEntry();if(en)ents.push(en);}
    for(const en of ents)await walk(en,'',out);
    enqueue(out);
  }else addFiles(dt.files);
};
async function walk(en,pre,out){
  if(en.isFile){const f=await new Promise(r=>en.file(r,()=>r(null)));if(f)out.push({file:f,sub:pre});}
  else if(en.isDirectory){
    const rd=en.createReader(),nx=pre?pre+'/'+en.name:en.name;
    while(true){const b=await new Promise(r=>rd.readEntries(r,()=>r([])));if(!b||!b.length)break;for(const c of b)await walk(c,nx,out);}
  }
}
function addFiles(fl){if(!fl)return;const a=[];for(let i=0;i<fl.length;i++){const f=fl[i],r=f.webkitRelativePath||'';a.push({file:f,sub:r.includes('/')?r.slice(0,r.lastIndexOf('/')):''});}enqueue(a);}
let upTotCnt=0,upTotBytes=0;
function enqueue(arr){
  if(!ST.writable||!arr.length)return;
  const atRoot=!(CUR.mode==='path'&&CUR.val&&CUR.val!=='vol0'&&CUR.val!=='scoped'),dir=atRoot?(ST.uploadPath||'vol0/Download/SupaBeam'):CUR.val;
  if(!upRun){upTotCnt=0;upTotBytes=0;}
  for(const x of arr){upTotCnt++;upTotBytes+=(x.file.size||0);upQ.push({file:x.file,sub:x.sub||'',dir});}
  if(!upRun)runUploads();
}
window.onbeforeunload=e=>{if(upRun){e.preventDefault();e.returnValue='';}};

async function runUploads(){
  upRun=true;jobAbort=false;syncWake();
  let done=0,doneBytes=0,okCnt=0,failCnt=0,diskFull=false;
  const inFlight=new Map(),t0=performance.now();
  const avg=upTotCnt>0?(upTotBytes/upTotCnt):0,lanes=(upTotCnt>=3&&avg<24*1048576)?3:1;
  $('progBan').classList.add('on');
  function paint(){
    let live=doneBytes;inFlight.forEach(v=>{live+=v;});
    const pct=upTotBytes>0?Math.min(100,Math.round((live*100)/upTotBytes)):Math.round((done*100)/Math.max(1,upTotCnt));
    const sec=Math.max(0.15,(performance.now()-t0)/1000),spd=live>65536?(' · '+sz(Math.round(live/sec))+'/s'):'';
    $('progFill').style.width=pct+'%';
    $('progTxt').textContent='Uploading '+Math.min(upTotCnt,done+1)+'/'+upTotCnt+spd+' ('+pct+'%)';
  }
  async function laneLoop(){
    while(upQ.length&&!jobAbort&&!diskFull){
      const j=upQ.shift();if(!j)break;
      let r=await sendOne(j,inFlight,paint);
      if(r==='full'){diskFull=true;upQ.length=0;upXhrs.forEach(x=>{try{x.abort();}catch(_){}});break;}
      if(!r&&!jobAbort&&!diskFull)r=await sendOne(j,inFlight,paint);
      if(r==='full'){diskFull=true;upQ.length=0;upXhrs.forEach(x=>{try{x.abort();}catch(_){}});break;}
      done++;
      if(r===true){okCnt++;doneBytes+=(j.file.size||0);}else failCnt++;
      paint();
    }
  }
  try{
    paint();
    const ws=[];for(let i=0;i<lanes;i++)ws.push(laneLoop());
    await Promise.all(ws);
  }finally{
    upXhrs.clear();upRun=false;syncWake();$('progBan').classList.remove('on');
  }
  if(!jobAbort){
    const dev=ST.device||$('devNm').textContent||'phone';
    if(diskFull)toast('Not enough storage on '+dev);
    else toast(failCnt?(okCnt+' sent to '+dev+', '+failCnt+' failed'):(okCnt+(okCnt===1?' file':' files')+' sent to '+dev+' successfully'));
    if(CUR.mode==='path')openPath(CUR.val,true,true);
  }
}
function sendOne(j,inFlight,paint){
  return new Promise(res=>{
    const x=new XMLHttpRequest();upXhrs.add(x);inFlight.set(x,0);
    x.open('PUT','/api/upload?dir='+encodeURIComponent(j.dir)+'&sub='+encodeURIComponent(j.sub)+'&name='+encodeURIComponent(j.file.name)+'&mtime='+(j.file.lastModified||0),true);
    x.upload.onprogress=e=>{if(e.lengthComputable){inFlight.set(x,e.loaded);paint();}};
    const fin=v=>{upXhrs.delete(x);inFlight.delete(x);res(v);};
    x.onload=()=>fin(x.status===507?'full':(x.status>=200&&x.status<300));
    x.onerror=x.onabort=()=>fin(false);
    x.send(j.file);
  });
}

setInterval(async()=>{
  if(document.hidden||upRun||dlRun)return;
  try{
    const r=await fetch('/api/ping');if(!r.ok)throw 0;
    const wasOff=off;fails=0;setOff(false);
    const d=await r.json();
    if((d.scopeSig&&ST.scopeSig&&d.scopeSig!==ST.scopeSig)||wasOff)await boot();
  }catch(_){if(++fails>=2)setOff(true);}
},2500);

boot();
</script></body></html>"""
}

