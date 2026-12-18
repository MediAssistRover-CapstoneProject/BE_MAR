/* Shared receive-only monitoring; the backend owns SOS assignment and call lifetime. */
(()=>{'use strict';
const $=id=>document.getElementById(id),sdk=window.LivekitClient;
let room=null,current=null,refreshTimer=null,lastFrame=0,frameHandle=null;
let accessToken='',signingIn=false,connecting=false,listPending=false;
let staffSignedIn=false,declining=false;
const manualCatalog=RobotDataCatalog.create({getToken:()=>accessToken});
let manualCatalogEpoch=0,manualCatalogLoading=false,manualIncidents=[];
let connectionGeneration=0;
let patrolAlertsPending=false,fallAlertsPending=false;
let fallIncident=null,reviewPending=false,fallPatientLocated=null;
let evidencePath='',evidenceUrl='',evidenceEpoch=0;
let reviewMap=null,routeLoading=null,routeReady=false,checkingIncident=false,fastCheckUntil=0;
let aiOverlay=null,overlaySequence=0,overlayAt=0,overlayCapture=null,overlayUntil=0,overlayTimer=null;
let liveMap=null,livePacket=null;
// Only compare timestamps from the same camera. Pi reports its own elapsed
// capture-to-send time, and the viewer uses a monotonic clock after receipt.
const overlayIdleMs=1000,overlayFrameBudgetMs=1500;
const overlayStates=new Set(['PERSON','OBSERVING','SUSPECTED_FALL','PERSON_ON_FLOOR']);
const cocoBones=[[0,1],[0,2],[1,3],[2,4],[3,5],[4,6],[5,6],[5,7],[7,9],[6,8],[8,10],
  [5,11],[6,12],[11,12],[11,13],[13,15],[12,14],[14,16]];
function drawJoints(ctx,joints,ox,oy,vw,vh,mirrored){
  if(!Array.isArray(joints)||joints.length>17)return 0;
  const points=new Map();
  for(const point of joints){
    if(!Array.isArray(point)||point.length!==3)continue;
    const [id,x,y]=point;
    if(!Number.isInteger(id)||id<0||id>=17
      ||![x,y].every(n=>Number.isFinite(n)&&n>=0&&n<=1))continue;
    points.set(id,[ox+(mirrored?1-x:x)*vw,oy+y*vh]);
  }
  ctx.save();
  ctx.strokeStyle='#28cce6';ctx.fillStyle='#ffd85d';ctx.lineWidth=2;
  ctx.beginPath();
  for(const [a,b] of cocoBones){
    if(!points.has(a)||!points.has(b))continue;
    ctx.moveTo(...points.get(a));ctx.lineTo(...points.get(b));
  }
  ctx.stroke();
  for(const point of points.values()){
    ctx.beginPath();ctx.arc(...point,3,0,Math.PI*2);ctx.fill();
  }
  ctx.restore();
  return points.size;
}
function clearOverlay(text='Chưa có dữ liệu nhận diện.'){
  clearTimeout(overlayTimer);overlayTimer=null;
  aiOverlay=null;overlayAt=0;
  hideLivePositions();
  const canvas=$('aiOverlay');canvas.getContext('2d').clearRect(0,0,canvas.width,canvas.height);
  $('overlayStatus').textContent=text;
}
function resetOverlaySource(text){
  overlaySequence=0;overlayCapture=null;overlayUntil=0;
  clearOverlay(text);
}
function receiveOverlay(payload,participant,topic,session){
  if(topic!=='mar.ai.overlay.v1'||participant?.identity!=='robot-'+session.robotId
    ||!ArrayBuffer.isView(payload)||!payload.byteLength||payload.byteLength>1200)return;
  try{
    const value=JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(payload));
    if(value.v!==1||value.media_session_id!==session.sessionId||!Number.isSafeInteger(value.seq)||value.seq<=overlaySequence
      ||!Number.isInteger(value.width)||!Number.isInteger(value.height)||value.width<32||value.width>640||value.height<32||value.height>640
      ||!['OK','PAUSED','DEGRADED'].includes(value.status)||!Array.isArray(value.detections)||value.detections.length>8)return;
    for(const d of value.detections){
      if(!d||!Array.isArray(d.bbox)||d.bbox.length!==4||d.bbox.some(n=>typeof n!=='number'||!Number.isFinite(n)||n<0||n>1)
        ||d.bbox[2]<=0||d.bbox[3]<=0||d.bbox[0]+d.bbox[2]>1.0002||d.bbox[1]+d.bbox[3]>1.0002
        ||typeof d.confidence!=='number'||!Number.isFinite(d.confidence)||d.confidence<0||d.confidence>1
        ||!overlayStates.has(d.state)||(d.track_id!==null&&(!Number.isSafeInteger(d.track_id)||d.track_id<0||d.track_id>1e9))
        ||d.distance_m!==undefined&&(typeof d.distance_m!=='number'||!Number.isFinite(d.distance_m)||d.distance_m<=0))return;
    }
    const captured=value.captured_at===undefined?null:Date.parse(value.captured_at);
    if(captured!==null&&(!Number.isFinite(captured)||typeof value.captured_at!=='string'))return;
    if(value.frame_age_ms!==undefined&&(!Number.isSafeInteger(value.frame_age_ms)||value.frame_age_ms<0))return;
    const hasBoxes=value.status==='OK'&&value.detections.length>0;
    if(overlayCapture!==null&&(captured===null?hasBoxes:captured<overlayCapture))return;
    const sameFrame=captured!==null&&captured===overlayCapture;
    // A second packet may supply corrected depth. Never let it restore a
    // removed box, or give the same camera exposure another full second.
    if(sameFrame&&hasBoxes&&(!aiOverlay?.detections.length||aiOverlay.status!=='OK'))return;
    const now=performance.now();
    const until=now+Math.min(overlayIdleMs,overlayFrameBudgetMs-(value.frame_age_ms??0));
    overlayUntil=sameFrame?Math.min(overlayUntil,until):until;
    if(captured!==null)overlayCapture=captured;
    if(!sameFrame)overlayAt=now;
    overlaySequence=value.seq;
    clearTimeout(overlayTimer);
    overlayTimer=setTimeout(drawOverlay,Math.ceil(Math.max(0,overlayUntil-now)));
    aiOverlay=value;drawOverlay();
  }catch{/* A malformed optional display packet never interrupts the call. */}
}
function estimateSource(method){
  if(method==='KEN_JOINT_CLUSTER')return 'Mức 2 · Đo quanh một khớp';
  if(method==='KEN_BOX_CLUSTER')return 'Mức 3 · Đo trong khung nhận diện';
  return '';
}
const metres=n=>n.toFixed(2).replace('.',',')+' m';
const xy=(x,y)=>'X '+metres(x)+' · Y '+metres(y);
const mapReasons=new Map([
  ['NO_POSE','Chờ vị trí robot'],['NO_DEPTH','Thiếu độ sâu'],['NO_TF','Chờ vị trí camera trên bản đồ'],
  ['STALE_FRAME','Ảnh đã cũ'],['VIEW_BLOCKED','Đường nhìn bị che trên bản đồ'],
  ['LOW_CONFIDENCE','Độ tin cậy thấp'],['AMBIGUOUS','Chưa phân biệt được đối tượng'],
  ['NO_ANCHOR','Thiếu điểm đo hợp lệ']
]);
const zoneStates=new Map([
  ['OUTSIDE','Ngoài vùng cấm'],['VERIFYING','Đang xác minh vùng cấm'],['INSIDE','Trong vùng cấm'],
  ['UNAVAILABLE','Chưa xác minh vùng cấm'],['NO_ZONE','Bản đồ chưa có vùng cấm'],['DISABLED','Giám sát vùng cấm đang tắt']
]);
function livePoint(d){
  return ['VERIFIED','ESTIMATED'].includes(d.map_quality)
    &&Number.isFinite(d.map_x_m)&&Number.isFinite(d.map_y_m)
    &&typeof d.map_id==='string'&&/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(d.map_id)
    &&typeof d.map_asset_hash==='string'&&/^[a-f0-9]{64}$/i.test(d.map_asset_hash);
}
function zoneLabel(d){
  if(d.zone_status==='VERIFYING'&&d.map_quality==='ESTIMATED'){
    if(!livePoint(d)||d.subject!=='DOLL'||!['JOINT','BOX'].includes(d.map_reason))
      return zoneStates.get('UNAVAILABLE');
    return d.map_reason==='BOX'?'Nghi vào vùng cấm · theo khung':'Nghi vào vùng cấm · theo thân';
  }
  if(['INSIDE','OUTSIDE'].includes(d.zone_status)&&(!livePoint(d)||d.map_quality!=='VERIFIED'))
    return zoneStates.get('UNAVAILABLE');
  if(d.zone_status==='INSIDE'&&d.map_reason==='HIPS')
    return d.subject==='DOLL'&&d.range_quality==='MEASURED'?'Trong vùng cấm · theo hai hông':zoneStates.get('UNAVAILABLE');
  if(d.zone_status==='INSIDE'&&d.map_reason==='FEET')return 'Trong vùng cấm · theo hai mắt cá';
  return zoneStates.get(d.zone_status);
}
function depthLabel(d){
  const parts=[];
  if(Number.isFinite(d.depth_m)&&d.depth_m>=.2&&d.depth_m<=4&&['MEASURED','ESTIMATED'].includes(d.range_quality)){
    const amount=metres(d.depth_m);
    parts.push((d.range_quality==='MEASURED'?'Độ sâu ':'Độ sâu ước tính ')+amount);
  }else if(d.range_quality!==undefined||d.depth_m!==undefined){
    parts.push('Chưa đo được độ sâu');
  }else if(Number.isFinite(d.distance_m)){
    parts.push(d.distance_m.toFixed(1).replace('.',',')+' m');
  }
  if(d.map_quality==='VERIFIED')parts.push('Đã định vị');
  if(d.map_quality==='ESTIMATED')parts.push('Vị trí ước tính');
  if(d.map_quality==='UNAVAILABLE')parts.push(mapReasons.get(d.map_reason)
    ||(d.subject==='DOLL'?'Chưa có tọa độ Ken':'Chưa có tọa độ người'));
  return parts.join(' · ');
}
function hideLivePositions(){
  livePacket=null;
  $('livePositions').hidden=$('liveMap').hidden=true;
  $('liveDetails').textContent=$('liveMapStatus').textContent='';
}
function releaseLiveMap(){
  hideLivePositions();
  liveMap?.bitmap?.close();
  liveMap=null;
}
$('reloadLiveMap').onclick=()=>{
  if(liveMap?.error){releaseLiveMap();drawOverlay();}
};
// LiveKit positions are a short-lived display layer only. Never write them
// into the incident, its response route, or the staff confirmation state.
function drawLivePositions(packet){
  if(livePacket===packet)return;
  livePacket=packet;
  const rows=packet.detections.filter(d=>d.map_quality||d.zone_status);
  const canvas=$('liveMap'),status=$('liveMapStatus');
  canvas.hidden=$('reloadLiveMap').hidden=true;status.textContent='';
  $('livePositions').hidden=!rows.length;
  $('liveDetails').textContent=rows.map(d=>[
    (d.subject==='DOLL'?'Ken':'Người')+(d.track_id===null?'':' #'+d.track_id),
    depthLabel(d),zoneLabel(d),livePoint(d)?xy(d.map_x_m,d.map_y_m):''
  ].filter(Boolean).join(' · ')).join('\n');
  const points=rows.filter(livePoint);
  if(!points.length)return;
  const mapId=points[0].map_id,assetHash=points[0].map_asset_hash.toLowerCase();
  if(points.some(d=>d.map_id!==mapId||d.map_asset_hash.toLowerCase()!==assetHash)){
    status.textContent='Tọa độ thuộc các bản đồ khác nhau.';return;
  }
  if(!liveMap||liveMap.mapId!==mapId||liveMap.assetHash!==assetHash){
    liveMap?.bitmap?.close();
    const pending=liveMap={mapId,assetHash};
    loadMapImage(mapId,assetHash).then(image=>{
      if(liveMap!==pending){image.bitmap.close();return;}
      Object.assign(pending,image);
      livePacket=null;drawOverlay();
    }).catch(()=>{
      if(liveMap!==pending)return;
      pending.error=true;
      livePacket=null;drawOverlay();
    });
  }
  if(!liveMap.bitmap){
    $('reloadLiveMap').hidden=!liveMap.error;
    status.textContent=liveMap.error?'Chưa tải được bản đồ đúng phiên bản.':'Đang tải bản đồ…';return;
  }
  const {geometry,bitmap}=liveMap;
  const visible=points.filter(d=>window.SavedMapNavigation.inside(geometry,d.map_x_m,d.map_y_m));
  if(!visible.length){status.textContent='Tọa độ nằm ngoài ảnh bản đồ.';return;}
  if(canvas.width!==bitmap.width||canvas.height!==bitmap.height){
    canvas.width=bitmap.width;canvas.height=bitmap.height;
  }
  const ctx=canvas.getContext('2d'),r=Math.max(3,Math.min(bitmap.width,bitmap.height)*.018);
  ctx.drawImage(bitmap,0,0);
  for(const d of visible){
    const {u,v}=window.SavedMapNavigation.mapToPixel(geometry,d.map_x_m,d.map_y_m);
    const estimated=d.map_quality==='ESTIMATED';
    ctx.fillStyle=estimated?'#7c3aed':'#075da8';ctx.strokeStyle='#fff';ctx.lineWidth=r*.3;ctx.beginPath();
    if(estimated){
      ctx.moveTo(u,v-r);ctx.lineTo(u+r,v);ctx.lineTo(u,v+r);ctx.lineTo(u-r,v);ctx.closePath();
    }else ctx.arc(u,v,r,0,Math.PI*2);
    ctx.fill();ctx.stroke();
    if(visible.length>1&&d.track_id!==null){
      ctx.font='bold '+(r*2)+'px system-ui';ctx.fillText('#'+d.track_id,u+r,v-r);
    }
  }
  canvas.hidden=false;
  status.textContent='Chấm xanh là vị trí đã xác minh. Hình thoi tím là vị trí ước tính.';
}
function drawOverlay(){
  const canvas=$('aiOverlay'),video=$('video'),ctx=canvas.getContext('2d');
  const w=video.clientWidth,h=video.clientHeight,scale=Math.min(window.devicePixelRatio||1,2);
  if(canvas.width!==Math.round(w*scale)||canvas.height!==Math.round(h*scale)){
    canvas.width=Math.round(w*scale);canvas.height=Math.round(h*scale);
  }
  ctx.setTransform(scale,0,0,scale,0,0);ctx.clearRect(0,0,w,h);
  if(!aiOverlay)return;
  const now=performance.now(),age=now-overlayAt;
  if(now>=overlayUntil){clearOverlay('Đang chờ kết quả AI mới; video vẫn hoạt động.');return;}
  if(!liveVideo()){clearOverlay('Chờ camera và kết quả AI mới.');return;}
  if(aiOverlay.status!=='OK'){
    hideLivePositions();
    $('overlayStatus').textContent=aiOverlay.status==='PAUSED'?'AI đang tạm nhường tác vụ ưu tiên.':'AI chưa phản hồi; video vẫn hoạt động.';return;
  }
  const n=aiOverlay.detections.length;
  $('overlayStatus').textContent=(n?`${n} khung nhận diện · `:'Chưa có khung nhận diện · ')+`đã nhận kết quả ${Math.max(0,age/1000).toFixed(1)} giây trước`;
  if(!$('overlayEnabled').checked||!video.videoWidth||!video.videoHeight){hideLivePositions();return;}
  const ratio=video.videoWidth/video.videoHeight;
  if(Math.abs(ratio-aiOverlay.width/aiOverlay.height)>.02){hideLivePositions();$('overlayStatus').textContent='Kích thước ảnh AI chưa khớp camera.';return;}
  drawLivePositions(aiOverlay);
  const fit=Math.min(w/video.videoWidth,h/video.videoHeight),vw=video.videoWidth*fit,vh=video.videoHeight*fit;
  const ox=(w-vw)/2,oy=(h-vh)/2;
  ctx.lineWidth=2;ctx.font='14px system-ui,sans-serif';
  const labels={PERSON:'Người',OBSERVING:'Đang quan sát',SUSPECTED_FALL:'Nghi té ngã',PERSON_ON_FLOOR:'Nghi nằm trên sàn'};
  const mirrored=$('mirrorVideo').checked;
  for(const d of aiOverlay.detections){
    const [x,y,bw,bh]=d.bbox,left=ox+(mirrored?1-x-bw:x)*vw,top=oy+y*vh;
    const joints=$('overlayJoints').checked?drawJoints(ctx,d.joints,ox,oy,vw,vh,mirrored):0;
    ctx.strokeStyle=d.state==='PERSON'?'#35d98b':d.state==='OBSERVING'?'#ffda65':'#ff6060';
    ctx.strokeRect(left,top,bw*vw,bh*vh);
    const title=d.subject==='DOLL'?(d.state==='PERSON'?'Ken':'Ken · '+labels[d.state]):labels[d.state];
    const text=title+(d.track_id===null?'':` #${d.track_id}`)
      +` · ${Math.round(d.confidence*100)}%`+(joints?` · ${joints}/17 khớp`:'');
    const estimate=d.map_quality==='ESTIMATED'?estimateSource(d.estimate_method):'';
    const zone=zoneLabel(d);
    const lines=[text,depthLabel(d),livePoint(d)?xy(d.map_x_m,d.map_y_m):'',zone,estimate].filter(Boolean);
    const height=lines.length*21+2;
    const tw=Math.min(w,Math.max(...lines.map(line=>ctx.measureText(line).width))+10);
    const tx=Math.max(0,Math.min(left,w-tw)),bottom=top+bh*vh;
    const ty=top>=height?top-height:bottom+height<=h?bottom:0;
    ctx.fillStyle='rgba(0,0,0,.82)';ctx.fillRect(tx,ty,tw,height);
    lines.forEach((line,i)=>{
      ctx.fillStyle=line===zone&&d.zone_status==='INSIDE'?'#ffab89':line===estimate?'#dac8ff':i?'#fff':ctx.strokeStyle;
      ctx.fillText(line,tx+5,ty+17+21*i,Math.max(1,tw-10));
    });
  }
}
$('overlayEnabled').addEventListener('change',drawOverlay);
$('overlayJoints').addEventListener('change',drawOverlay);
$('mirrorVideo').addEventListener('change',()=>{
  $('video').style.transform=$('mirrorVideo').checked?'scaleX(-1)':'';
  drawOverlay();
});
new ResizeObserver(drawOverlay).observe($('videoStage'));
setInterval(()=>{if(room)drawOverlay();},200);
function message(value,error=false){$('status').textContent=value;$('status').className=error?'error':'';}
async function request(path,body,token='',keepalive=false,timeoutMs=8000){
  const result=await fetch(path,{
    method:body===undefined?'GET':'POST',
    headers:{...(token?{Authorization:'Bearer '+token}:{}),...(body!==undefined?{'Content-Type':'application/json'}:{})},
    body:body===undefined?undefined:JSON.stringify(body),cache:'no-store',keepalive,
    ...(keepalive?{}:{signal:AbortSignal.timeout(timeoutMs)})
  });
  const value=await result.json().catch(()=>null);
  if(!result.ok)throw Object.assign(Error(value?.message||('HTTP '+result.status)),{status:result.status});
  return value?.data??value;
}
function api(path,body,keepalive=false,timeoutMs=8000){
  if(!accessToken)throw Error('Cần đăng nhập tài khoản Staff/Admin.');
  return request(path,body,accessToken,keepalive,timeoutMs);
}
function selectValue(element,value,label){
  if(value&&!Array.from(element.options).some(option=>option.value===value))element.add(new Option(label||value,value));
  element.value=value||'';
}
function catalogOptions(element,rows,placeholder,selected=element.value){
  const previous=Array.from(element.options).find(option=>option.value===selected)?.textContent;
  element.replaceChildren(new Option(placeholder,''),...rows.map(row=>new Option(row.label,row.id)));
  selectValue(element,selected,previous);
}
function showManualIncidents(selected=$('incident').value){
  const robotId=$('robot').value;
  const rows=manualIncidents.filter(row=>!robotId||row.raw.robotId===robotId);
  if(selected&&manualIncidents.some(row=>row.id===selected)&&!rows.some(row=>row.id===selected))selected='';
  catalogOptions($('incident'),rows,'Không chọn sự cố',selected);
}
async function loadManualCatalog(reload=false){
  if(!accessToken||room||connecting)return;
  const token=accessToken,epoch=++manualCatalogEpoch;
  if(reload)manualCatalog.invalidate();
  manualCatalogLoading=true;buttons();
  $('callCatalogStatus').textContent='Đang tải robot và sự cố…';
  try{
    const [robots,incidents]=await Promise.all([manualCatalog.robots(),manualCatalog.incidents()]);
    if(epoch!==manualCatalogEpoch||accessToken!==token)return;
    manualIncidents=incidents.filter(row=>['OPEN','ACKNOWLEDGED','IN_PROGRESS'].includes(row.raw.status));
    catalogOptions($('robot'),robots,'Chọn robot');
    const selected=manualIncidents.find(row=>row.id===$('incident').value);
    if(selected&&!$('robot').value)selectValue($('robot'),selected.raw.robotId,selected.raw.robotId);
    showManualIncidents();
    $('callCatalogStatus').textContent=robots.length
      ?'Chọn robot và sự cố nếu cần. Chỉ hiển thị sự cố đang xử lý trong phạm vi được phép.'
      :'Chưa có robot. Tải lại danh sách sau khi đăng ký robot.';
  }catch(error){
    if(epoch===manualCatalogEpoch&&accessToken===token)$('callCatalogStatus').textContent=error.message+' Bấm tải lại để thử lại.';
  }finally{
    if(epoch===manualCatalogEpoch&&accessToken===token){manualCatalogLoading=false;buttons();}
  }
}
function buttons(){
  const active=!!room,busy=active||connecting||declining;
  $('create').disabled=busy||!accessToken||manualCatalogLoading||!$('robot').value;
  $('robot').disabled=$('incident').disabled=$('reloadCallCatalog').disabled=busy||!accessToken||manualCatalogLoading;
  $('refresh').disabled=busy||listPending||!accessToken;
  $('signOut').disabled=busy;
  $('loginButton').disabled=$('tokenSignIn').disabled=signingIn;
  $('end').disabled=!active||connecting;
  $('end').textContent=current?.mode==='MONITOR'?'Rời camera':'Kết thúc phiên';
  $('mic').disabled=!active||connecting||current?.mode!=='ASSIST';
  $('enableAudio').disabled=!active||connecting||current?.mode!=='ASSIST';
  reviewButtons();
}
function liveVideo(){return !!room&&lastFrame>0&&performance.now()-lastFrame<3000;}
function fallReviewVideo(){return current?.mode==='MONITOR'&&current.incidentId===fallIncident?.incidentId&&liveVideo();}
function reviewButtons(){
  const pending=['OPEN','ACKNOWLEDGED'].includes(fallIncident?.status);
  const handling=fallIncident?.status==='IN_PROGRESS';
  $('confirmFall').disabled=reviewPending||connecting||!fallReviewVideo();
  $('confirmFall').hidden=!pending;
  $('showResponseRoute').hidden=!handling||fallPatientLocated!==true;
  $('showResponseRoute').disabled=reviewPending;
  $('showResponseRoute').textContent='Tải đường tới vị trí người';
  $('fallResolution').hidden=!pending&&!handling;
  $('resolveFall').hidden=!handling;
  $('dismissFall').hidden=!pending;
  $('resolveFall').disabled=$('dismissFall').disabled=reviewPending||!$('fallResolutionNote').value.trim();
}
function resetEvidence(){
  ++evidenceEpoch;
  const photo=$('fallPhoto'),button=$('toggleEvidence');
  photo.hidden=true;
  if(evidenceUrl){
    photo.removeAttribute('src');
    URL.revokeObjectURL(evidenceUrl);
    evidenceUrl='';
  }
  button.disabled=false;
  button.textContent='Xem ảnh lúc ghi nhận nghi ngã';
  button.setAttribute('aria-expanded','false');
  $('evidenceStatus').textContent='';
}
function showEvidenceLink(incident){
  // Never forward a bearer token to a URL supplied by an incident.
  const expected=incident&&'/api/v1/emergency-incidents/'+encodeURIComponent(incident.incidentId)+'/snapshot';
  const path=accessToken&&!staffSignedIn&&expected&&incident.sourceEvidenceRef===expected?expected:'';
  if(path!==evidencePath)resetEvidence();
  evidencePath=path;
  $('fallEvidence').hidden=!path;
}
$('toggleEvidence').onclick=async()=>{
  if(!accessToken||staffSignedIn||!evidencePath||$('toggleEvidence').disabled)return;
  if(evidenceUrl){resetEvidence();return;}
  const epoch=++evidenceEpoch,token=accessToken,button=$('toggleEvidence');
  button.disabled=true;
  $('evidenceStatus').textContent='Đang tải ảnh…';
  try{
    const result=await fetch(evidencePath,{headers:{Authorization:'Bearer '+token,Accept:'image/jpeg'},
      cache:'no-store',redirect:'error',signal:AbortSignal.timeout(8000)});
    if(!result.ok||result.headers.get('Content-Type')?.split(';')[0]!=='image/jpeg'){
      throw Error(result.status===404?'Ảnh chưa có hoặc đã hết hạn.':'Không tải được ảnh. Vui lòng thử lại.');
    }
    const blob=await result.blob();
    if(epoch!==evidenceEpoch||accessToken!==token)return;
    evidenceUrl=URL.createObjectURL(blob);
    const photo=$('fallPhoto');
    photo.src=evidenceUrl;
    photo.hidden=false;
    button.textContent='Ẩn ảnh';
    button.setAttribute('aria-expanded','true');
    const time=Date.parse(fallIncident.occurredAt);
    $('evidenceStatus').textContent='Ảnh lưu khi ghi nhận sự cố'+
      (Number.isFinite(time)?' · '+new Date(time).toLocaleString('vi-VN'):'');
  }catch(error){
    if(epoch===evidenceEpoch)$('evidenceStatus').textContent=error.message;
  }finally{if(epoch===evidenceEpoch)button.disabled=false;}
};
function clearReview(){
  showEvidenceLink(null);
  fallIncident=null;fallPatientLocated=null;
  fastCheckUntil=0;routeReady=false;routeLoading=null;
  reviewMap?.bitmap.close();reviewMap=null;
  $('fallReview').hidden=true;
  $('responseMap').hidden=true;
  $('fallResolutionNote').value='';
  $('routeStatus').textContent='';
}
function selectFall(incident){
  if(fallIncident?.incidentId!==incident.incidentId){
    clearReview();
    fastCheckUntil=performance.now()+15000;
  }
  fallIncident=incident;
  showEvidenceLink(incident);
  $('fallReview').hidden=false;
  $('fallReviewStatus').textContent=incident.status==='IN_PROGRESS'
    ?'Đang xử lý. Cập nhật kết quả sau khi hỗ trợ xong.'
    :'Quan sát camera trực tiếp trước khi xác nhận.';
  reviewButtons();
}
async function loadReview(session){
  if(session.mode!=='MONITOR'||!session.incidentId)return;
  const incident=await api('/api/v1/emergency-incidents/'+session.incidentId);
  if(current?.sessionId!==session.sessionId||incident.robotId!==session.robotId||incident.incidentType!=='AI_SUSPECTED_FALL'
      ||!['OPEN','ACKNOWLEDGED','IN_PROGRESS'].includes(incident.status))return;
  selectFall(incident);
  await drawResponseRoute(incident);
}
// The alert may arrive before the RGB-D fix. Reuse the incident list and
// briefly check the selected incident itself, never poll the route or PNG.
async function syncFallReview(latest){
  const previous=fallIncident;
  if(!accessToken||!previous||reviewPending||checkingIncident||routeLoading||document.hidden)return;
  checkingIncident=true;
  try{
    if(!latest)latest=await api('/api/v1/emergency-incidents/'+previous.incidentId);
    if(previous!==fallIncident||reviewPending||routeLoading||latest.incidentId!==previous.incidentId
       ||latest.robotId!==previous.robotId||latest.rowVersion<previous.rowVersion)return;
    if(!['OPEN','ACKNOWLEDGED','IN_PROGRESS'].includes(latest.status)){clearReview();return;}
    // Upload can finish after the location is already verified.
    showEvidenceLink(latest);
    const changed=latest.status!==previous.status||latest.xM!==previous.xM||latest.yM!==previous.yM
      ||latest.mapId!==previous.mapId||(!fallPatientLocated&&latest.rowVersion!==previous.rowVersion);
    if(routeReady&&!changed)return;
    selectFall(latest);
    await drawResponseRoute(latest);
  }catch(error){
    if(fallIncident===previous||fallIncident===latest){
      if([401,403,404].includes(error.status))clearReview();
      else if(!routeReady)$('routeStatus').textContent='Chưa cập nhật được vị trí. '+error.message;
    }
  }finally{checkingIncident=false;}
}
setInterval(()=>{
  if(fallIncident&&!fallPatientLocated&&performance.now()<fastCheckUntil)syncFallReview();
},1500);
async function drawResponseRoute(incident){
  if(routeLoading===incident)return;
  routeLoading=incident;routeReady=false;
  try{
    await renderResponseRoute(incident);
    if(fallIncident===incident)routeReady=true;
  }finally{if(routeLoading===incident)routeLoading=null;}
}
async function loadMapImage(mapId,assetHash){
  const mapUrl='/api/v1/maps/'+encodeURIComponent(mapId);
  const [meta,imageResponse]=await Promise.all([api(mapUrl+'/image-metadata'),fetch(mapUrl+'/image.png',{
    headers:{Authorization:'Bearer '+accessToken,Accept:'image/png'},cache:'no-store',signal:AbortSignal.timeout(8000)
  })]);
  if(!imageResponse.ok||!assetHash||meta.map_id!==mapId||meta.asset_hash?.toLowerCase()!==assetHash||
      imageResponse.headers.get('X-Map-Asset-Hash')?.toLowerCase()!==assetHash)throw Error('Ảnh bản đồ không khớp phiên bản vị trí.');
  const geometry=window.SavedMapNavigation.geometry(meta);
  const bitmap=await createImageBitmap(await imageResponse.blob());
  if(bitmap.width!==meta.width_px||bitmap.height!==meta.height_px){
    bitmap.close();throw Error('Kích thước ảnh không khớp bản đồ.');
  }
  return {mapId,assetHash,geometry,bitmap};
}
async function renderResponseRoute(incident){
  const kind=incident.status==='IN_PROGRESS'?'response-route':'location';
  const route=await api('/api/v1/emergency-incidents/'+incident.incidentId+'/'+kind);
  if(fallIncident!==incident)return;
  const validPoint=p=>Number.isFinite(p?.xCm)&&Number.isFinite(p?.yCm);
  const patient=validPoint(route.patientLocation)?route.patientLocation:null;
  // A subsequent verified measurement supersedes the estimate, even when
  // the response still contains both fields for audit purposes.
  const estimated=!patient&&validPoint(route.estimatedPatientLocation)?route.estimatedPatientLocation:null;
  const observation=validPoint(route.robotObservationLocation)?route.robotObservationLocation:null;
  fallPatientLocated=!!patient;reviewButtons();
  const hasPatientRoute=fallPatientLocated&&route.status==='FOUND'&&['PATIENT_RGBD','PATIENT_RGBD_NEARBY_WALKABLE'].includes(route.destinationBasis);
  const routeIssue=route.reason==='ORIGIN_ENDPOINT_MISSING_ON_MAP'?'Phòng SOS cần một điểm xuất phát trên bản đồ này.'
    :route.reason==='PATIENT_LOCATION_UNAVAILABLE'?'Chưa xác định được vị trí người bằng camera chiều sâu.'
    :route.reason==='FALL_VIEWPOINT_UNAVAILABLE'?'Chưa có tọa độ RGB-D hoặc pose hợp lệ tại lúc phát hiện.'
    :route.reason||'';
  if(!route.mapId||!patient&&!observation&&!estimated){
    $('responseMap').hidden=true;
    $('routeStatus').textContent=routeIssue||'Chưa có vị trí trên bản đồ.';
    return;
  }
  const assetHash=route.mapAssetHash?.toLowerCase();
  if(!reviewMap||reviewMap.mapId!==route.mapId||reviewMap.assetHash!==assetHash){
    $('responseMap').hidden=true;
    const image=await loadMapImage(route.mapId,assetHash);
    if(fallIncident!==incident){image.bitmap.close();return;}
    reviewMap?.bitmap.close();
    reviewMap=image;
  }
  {
    const {bitmap,geometry:mapGeometry}=reviewMap;
    const canvas=$('responseMap');canvas.width=bitmap.width;canvas.height=bitmap.height;
    const ctx=canvas.getContext('2d');ctx.drawImage(bitmap,0,0);
    const points=(hasPatientRoute&&Array.isArray(route.points)?route.points:[])
      .map(p=>window.SavedMapNavigation.mapToPixel(mapGeometry,p.xCm/100,p.yCm/100));
    if(points.length>1){
      ctx.lineWidth=2;ctx.strokeStyle='#065fd4';ctx.lineJoin='round';ctx.beginPath();
      points.forEach(({u,v},i)=>i?ctx.lineTo(u,v):ctx.moveTo(u,v));ctx.stroke();
    }
    const nearby=route.destinationBasis==='PATIENT_RGBD_NEARBY_WALKABLE';
    const markers=[[hasPatientRoute?route.origin:null,'#065fd4'],[hasPatientRoute&&nearby?route.destination:null,'#065fd4'],
      [observation,'#d87800'],[patient,'#af1717'],[estimated,'#7c3aed']];
    for(const [position,color] of markers){
      if(!validPoint(position))continue;
      const {u,v}=window.SavedMapNavigation.mapToPixel(mapGeometry,position.xCm/100,position.yCm/100);
      ctx.fillStyle=color;ctx.strokeStyle='#fff';ctx.lineWidth=.7;ctx.beginPath();
      if(position===estimated){
        ctx.moveTo(u,v-4);ctx.lineTo(u+4,v);ctx.lineTo(u,v+4);ctx.lineTo(u-4,v);ctx.closePath();
      }else ctx.arc(u,v,3,0,Math.PI*2);
      ctx.fill();ctx.stroke();
    }
    canvas.hidden=false;
    let summary;
    if(estimated){
      const source=estimateSource(route.estimateMethod);
      const range=route.estimatedRangeM;
      const details=[source?'Vị trí Ken ước tính (hình thoi tím)':'Vị trí ước tính (hình thoi tím)',source];
      if(Number.isFinite(range)&&range>=.2&&range<=5)details.push('Độ sâu ước tính '+metres(range));
      summary=details.filter(Boolean).join(' · ')+'. Hãy kiểm tra qua camera. Chỉ dẫn đường khi đã xác minh tọa độ.';
    }else if(!patient){
      summary='Chưa xác định vị trí người. Bản đồ sẽ cập nhật khi có tọa độ.';
    }else{
      const target=nearby?'ô đi bộ gần người (xanh dương)':'vị trí người (đỏ)';
      summary=hasPatientRoute?'Phòng SOS (xanh dương) → '+target+' · '+(route.distanceCm/100).toFixed(1)+' m'
        :route.status==='PREVIEW'?'Vị trí đã ghi nhận · Xác nhận qua camera để vẽ đường đi bộ.'
        :'Đã đánh dấu vị trí. Chưa có đường đi · '+routeIssue;
      if(!hasPatientRoute||nearby)summary+=' · Vị trí người (đỏ)';
      if(Number.isFinite(route.cameraRangeM))summary+=' · Độ sâu '+metres(route.cameraRangeM);
    }
    if(observation)summary+=' · Robot lúc quan sát (cam)';
    const captured=estimated?route.estimatedCapturedAt:route.destinationCapturedAt;
    if(captured&&Number.isFinite(Date.parse(captured)))summary+=' · Ghi nhận '+new Date(captured).toLocaleTimeString('vi-VN');
    canvas.setAttribute('aria-label',summary);
    $('routeStatus').textContent=summary;
  }
}
async function reviewOperation(confirm){
  if(reviewPending||!fallIncident||confirm&&!fallReviewVideo())return;
  const incident=fallIncident;reviewPending=true;reviewButtons();
  try{
    if(confirm){
      const verified=await api('/api/v1/emergency-incidents/'+incident.incidentId+'/confirm',{});
      if(fallIncident?.incidentId!==incident.incidentId)return;
      selectFall(verified);
    }
    await drawResponseRoute(fallIncident);
  }catch(error){if(fallIncident?.incidentId===incident.incidentId)$('routeStatus').textContent=error.message;}
  finally{reviewPending=false;reviewButtons();}
}
async function finishFall(action){
  const note=$('fallResolutionNote').value.trim();
  if(reviewPending||!fallIncident||!note)return;
  const incident=fallIncident;reviewPending=true;reviewButtons();
  try{
    await api('/api/v1/emergency-incidents/'+incident.incidentId+'/'+action,{resolutionNote:note});
    if(fallIncident?.incidentId===incident.incidentId)clearReview();
    message(action==='resolve'?'Đã ghi nhận xử lý xong.':'Đã ghi nhận báo nhầm.');
    await refreshFallAlerts();
  }catch(error){if(fallIncident?.incidentId===incident.incidentId)$('routeStatus').textContent=error.message;}
  finally{reviewPending=false;reviewButtons();}
}
function authView(label){
  $('staffLogin').hidden=$('tokenTools').hidden=!!accessToken;
  $('signOut').hidden=$('callPanel').hidden=!accessToken;
  $('authStatus').textContent=label;
  buttons();
}
function clearSignIn(label){
  releaseLiveMap();
  accessToken='';
  staffSignedIn=false;
  ++manualCatalogEpoch;manualCatalogLoading=false;manualIncidents=[];manualCatalog.invalidate();
  $('robot').replaceChildren(new Option('Chọn robot',''));
  $('incident').replaceChildren(new Option('Không chọn sự cố',''));
  $('callCatalogStatus').textContent='';
  $('sessions').replaceChildren();
  $('patrolAlerts').replaceChildren();
  $('patrolAlertStatus').textContent='';
  $('fallAlerts').replaceChildren();
  $('fallAlertStatus').textContent='';
  clearReview();
  authView(label);
}
async function signIn(loadToken){
  if(signingIn||accessToken)return;
  signingIn=true;buttons();
  try{
    const token=await loadToken();
    const account=await request('/api/v1/auth/me',undefined,token);
    if(account.mustChangePassword)throw Error('Đổi mật khẩu trước khi nhận SOS.');
    if(!['STAFF','ADMIN'].includes(account.role))throw Error('Cần tài khoản Staff/Admin.');
    accessToken=token;
    staffSignedIn=account.role==='STAFF';
    $('staffLogin').reset();$('token').value='';
    authView('Đã đăng nhập · '+(account.fullName||account.username));
    message('Đang chờ phiên được giao.');
    restoreManualLink();
    loadManualCatalog();
    await refreshPanel();
    if(requestedIncident){
      const incident=await api('/api/v1/emergency-incidents/'+encodeURIComponent(requestedIncident));
      if(accessToken===token&&incident.incidentType==='AI_SUSPECTED_FALL'
        &&['OPEN','ACKNOWLEDGED','IN_PROGRESS'].includes(incident.status)){
        selectFall(incident);
        await drawResponseRoute(incident);
      }
    }
  }catch(e){authView(e.message);}
  finally{signingIn=false;buttons();}
}
async function leave(){
  ++connectionGeneration;
  resetOverlaySource();releaseLiveMap();
  const previous=room;room=null;current=null;clearInterval(refreshTimer);refreshTimer=null;
  if(frameHandle!=null&&$('video').cancelVideoFrameCallback)$('video').cancelVideoFrameCallback(frameHandle);frameHandle=null;
  if(previous){previous.removeAllListeners();await previous.disconnect();}
  $('video').srcObject=null;$('audio').replaceChildren();buttons();
}
async function observerCredentials(session,generation){
  const deadline=performance.now()+10000,viewerId=crypto.randomUUID();
  for(;;){
    if(generation!==connectionGeneration)throw Error('Đã ngừng kết nối camera.');
    const remaining=Math.ceil(deadline-performance.now());
    if(remaining<=0)throw Error('Robot chưa kết nối camera; thử lại sau.');
    try{
      const join=await api('/api/v1/media-sessions/'+session.sessionId+'/observer-token',
        {viewerId},false,Math.min(8000,remaining));
      if(generation!==connectionGeneration)throw Error('Đã ngừng kết nối camera.');
      return join;
    }catch(error){
      if(error.message!=='MEDIA_CAMERA_CONNECTING'||performance.now()>=deadline)throw error;
      message('Đang chờ robot kết nối camera…');
      await new Promise(resolve=>setTimeout(resolve,400));
    }
  }
}
async function connect(openSession){
  if(!sdk)throw Error('Chưa tải được WebRTC SDK.');
  if(room||connecting||declining)return;
  const generation=++connectionGeneration;
  connecting=true;buttons();
  try{
    clearReview();
    const requested=await openSession();
    const session=requested.mode==='MONITOR'&&requested.staffAccountId?requested
      :await api('/api/v1/media-sessions/'+requested.sessionId+'/accept',{});
    const join=session.mode==='MONITOR'?await observerCredentials(session,generation)
      :await api('/api/v1/media-sessions/'+session.sessionId+'/join-token',{});
    if(generation!==connectionGeneration)throw Error('Đã ngừng kết nối camera.');
    current=session;lastFrame=0;const active=new sdk.Room({adaptiveStream:true,dynacast:true});room=active;
    resetOverlaySource();
    active.on(sdk.RoomEvent.DataReceived,(payload,participant,kind,topic)=>{
      if(room===active)receiveOverlay(payload,participant,topic,session);
    });
    active.on(sdk.RoomEvent.TrackSubscribed,(track,publication,participant)=>{
      if(participant.identity!=='robot-'+session.robotId)return;
      if(track.kind===sdk.Track.Kind.Video){resetOverlaySource();track.attach($('video'));message('Đã nhận camera robot.');}
      else if(session.mode==='ASSIST'&&track.kind===sdk.Track.Kind.Audio){const el=track.attach();el.autoplay=true;$('audio').appendChild(el);}
    });
    active.on(sdk.RoomEvent.TrackUnsubscribed,track=>track.detach().forEach(el=>{
      if(el===$('video')){lastFrame=0;clearOverlay('Chờ camera và kết quả AI mới.');reviewButtons();}
      else el.remove();
    }));
    active.on(sdk.RoomEvent.Reconnecting,()=>{lastFrame=0;resetOverlaySource('Đang kết nối lại; khung AI đã xóa.');reviewButtons();message('Đang kết nối lại cuộc gọi…');});
    active.on(sdk.RoomEvent.Reconnected,()=>message('Đã kết nối lại.'));
    active.on(sdk.RoomEvent.Disconnected,()=>{if(room===active){leave().catch(()=>{});message('Cuộc gọi đã ngắt. Kiểm tra trạng thái phiên trước khi mở lại.');}});
    message('Đang kết nối WebRTC; chờ camera robot…');buttons();
    await active.connect(join.url,join.token,{rtcConfig:{iceTransportPolicy:$('relay').checked?'relay':'all'}});
    if(session.mode==='ASSIST'){
      try{await active.localParticipant.setMicrophoneEnabled(true,{echoCancellation:true,noiseSuppression:true,autoGainControl:true});}
      catch(e){message('Đã kết nối. Chưa bật được micro staff; bấm nút micro để thử lại.',true);}
    }
    if(session.mode==='ASSIST')await active.startAudio().catch(()=>message('Bấm “Bật âm thanh” để nghe micro robot.'));
    if($('video').requestVideoFrameCallback){const seen=()=>{if(room!==active)return;lastFrame=performance.now();reviewButtons();frameHandle=$('video').requestVideoFrameCallback(seen);};frameHandle=$('video').requestVideoFrameCallback(seen);}
    loadReview(session).catch(e=>message(e.message,true));
    refreshTimer=setInterval(async()=>{
      try{const state=await api('/api/v1/media-sessions/'+session.sessionId);
        if(room!==active)return;
        reviewButtons();
        if(['ENDED','FAILED','EXPIRED'].includes(state.state)){await leave();message('Phiên '+state.state+' · '+(state.endReason||''));return;}
        if(lastFrame&&performance.now()-lastFrame>3000)message('Camera chưa có frame mới; kiểm tra đường truyền. Âm thanh có thể vẫn đang hoạt động.');
      }catch(e){if(room===active)message('Chưa nhận được trạng thái BE: '+e.message,true);}
    },5000);
    buttons();
  }catch(e){
    await leave();
    if(e.status===401)clearSignIn('Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.');
    throw e;
  }finally{connecting=false;buttons();}
}
function canDecline(session){
  return staffSignedIn&&session.state==='RINGING'&&!!session.incidentId&&!session.staffAccountId;
}
async function declineSession(session){
  if(!accessToken||room||connecting||declining||!canDecline(session))return;
  const token=accessToken;
  declining=true;buttons();
  try{
    const result=await api('/api/v1/media-sessions/'+session.sessionId+'/decline',{});
    if(token!==accessToken)return;
    if(result?.state==='ENDED'&&result.endReason==='STAFF_DECLINED'){
      message('Đã từ chối phiên liên lạc. Sự cố vẫn cần xử lý.');
    }else message('Trạng thái phiên đã thay đổi. Hãy kiểm tra lại.',true);
  }catch(error){
    if(token===accessToken)message(error.message,true);
  }finally{
    declining=false;buttons();
    if(token===accessToken)await refresh();
  }
}
async function refresh(){
  if(!accessToken||room||connecting||declining||listPending)return;
  const token=accessToken;
  listPending=true;buttons();
  try{
    const list=await api('/api/v1/media-sessions');
    if(token!==accessToken||room||connecting||declining)return;
    const sessions=$('sessions');
    sessions.replaceChildren();
    for(const session of list){
      const li=document.createElement('li'),text=document.createElement('span'),button=document.createElement('button');
      text.textContent=session.sessionId+' · '+session.mode+' · '+session.state+' ';
      button.textContent='Nhận / Kết nối';
      button.onclick=()=>connect(()=>session).catch(e=>message(e.message,true));
      li.append(text,button);
      if(canDecline(session)){
        const decline=document.createElement('button');
        decline.textContent=session.mode==='MONITOR'?'Từ chối xem camera':'Từ chối cuộc gọi';
        decline.type='button';
        decline.onclick=async()=>{
          if(token!==accessToken||room||connecting||declining)return;
          button.disabled=decline.disabled=true;
          try{await declineSession(session);}
          finally{button.disabled=decline.disabled=false;}
        };
        li.append(decline);
      }
      sessions.append(li);
    }
    if(!list.length){
      const li=document.createElement('li');
      li.textContent='Không có phiên đang mở trong phạm vi tài khoản.';
      sessions.append(li);
    }
  }catch(e){
    if(token===accessToken){
      if(e.status===401)clearSignIn('Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.');
      else message(e.message,true);
    }
  }finally{listPending=false;buttons();}
}
async function refreshPatrolAlerts(){
  if(!accessToken||patrolAlertsPending)return;
  const token=accessToken;
  const list=$('patrolAlerts'),status=$('patrolAlertStatus');
  patrolAlertsPending=true;
  try{
    const pages=await Promise.all(['OPEN','ACKNOWLEDGED'].map(state=>
      api('/api/v1/alerts?type=PATROL_RESTRICTED_INTRUSION&status='+state+'&size=10')));
    if(token!==accessToken)return;
    const items=pages.flatMap(page=>page.content||[]);
    status.textContent=items.length?'Có cảnh báo vùng cấm cần xử lý.':'Không có cảnh báo vùng cấm đang mở.';
    list.replaceChildren(...items.map(alert=>{
      const item=document.createElement('li'),label=document.createElement('span');
      const data=alert.dataJson||{},point=data.person_location;
      label.textContent=alert.message+' · '+new Date(data.detected_at||alert.createdAt).toLocaleString('vi-VN');
      if(point&&Number.isFinite(point.rangeM))label.textContent+=' · Độ sâu '+metres(point.rangeM);
      if(Number.isFinite(point?.xM)&&Number.isFinite(point?.yM))label.textContent+=' · '+xy(point.xM,point.yM);
      if(data.routing_status&&data.routing_status!=='ASSIGNED')label.textContent+=' · Chưa phân công staff';
      item.append(label);
      const action=(text,run)=>{
        const button=document.createElement('button');button.textContent=text;
        button.onclick=async()=>{
          button.disabled=true;
          try{await run();if(token===accessToken){patrolAlertsPending=false;await refreshPatrolAlerts();}}
          catch(error){if(token===accessToken)status.textContent=error.message;}
          finally{button.disabled=false;}
        };item.append(button);return button;
      };
      if(alert.status==='OPEN')action('Đã nhận',()=>api('/api/v1/alerts/'+alert.alertId+'/acknowledge',{}));
      const camera=action('Xem camera',()=>connect(()=>api('/api/v1/media-sessions',{
        robotId:data.robot_id,mode:'MONITOR'})));
      camera.disabled=!data.robot_id||!!room||connecting;
      action('Đã xử lý',async()=>{
        if(alert.status==='OPEN')await api('/api/v1/alerts/'+alert.alertId+'/acknowledge',{});
        await api('/api/v1/alerts/'+alert.alertId+'/resolve',{});
      });
      action('Báo nhầm',()=>api('/api/v1/alerts/'+alert.alertId+'/false-alarm',{
        reason:'Staff xác minh đây là cảnh báo vùng cấm bị nhầm.'}));
      return item;
    }));
  }catch(error){
    if(token===accessToken){
      if(error.status===403 || error.status===401)list.replaceChildren();
      status.textContent=error.status===403?'Cảnh báo vùng cấm dành cho admin và nhân viên đang trực SOS.':'Chưa tải được cảnh báo vùng cấm. '+error.message;
    }
  }finally{patrolAlertsPending=false;}
}
async function refreshFallAlerts(){
  if(!accessToken||fallAlertsPending)return;
  const token=accessToken;
  const list=$('fallAlerts'),status=$('fallAlertStatus');
  const routing={
    ASSIGNED:'Đã phân công staff SOS',
    NO_ACTIVE_SHIFT:'Chưa có staff đang trực tại phòng SOS',
    AMBIGUOUS_SHIFT:'Có nhiều staff đang trực tại phòng SOS',
    NO_MONITORING_ROOM:'Chưa cấu hình phòng SOS',
    ROOM_UNAVAILABLE:'Phòng SOS không khả dụng'
  };
  fallAlertsPending=true;
  try{
    const page=await api('/api/v1/emergency-incidents?type=AI_SUSPECTED_FALL&size=10');
    if(token!==accessToken)return;
    if(fallIncident)syncFallReview((page.content||[]).find(row=>row.incidentId===fallIncident.incidentId));
    const items=(page.content||[]).filter(incident=>['OPEN','ACKNOWLEDGED','IN_PROGRESS'].includes(incident.status));
    status.textContent=items.length?'':'Không có cảnh báo nghi té ngã đang mở trong phạm vi tài khoản.';
    list.replaceChildren(...items.map(incident=>{
      const item=document.createElement('li');
      const time=new Date(incident.occurredAt).toLocaleString('vi-VN');
      const review=incident.status==='IN_PROGRESS'?'Đang xử lý':'Chờ xác minh';
      const open=document.createElement('button');
      const located=Number.isFinite(incident.xM)&&Number.isFinite(incident.yM);
      open.textContent=incident.status==='IN_PROGRESS'&&located?'Xem đường đi':'Xem vị trí';
      open.onclick=()=>{
        if(reviewPending||connecting)return;
        const selected=fallIncident?.incidentId===incident.incidentId&&fallIncident.rowVersion>incident.rowVersion
          ?fallIncident:incident;
        selectFall(selected);
        drawResponseRoute(selected).catch(error=>{
          if(fallIncident===selected)$('routeStatus').textContent=error.message;
        });
      };
      item.append([incident.description,time,review,routing[incident.sosRoutingStatus]].filter(Boolean).join(' · ')+' ',open);
      return item;
    }));
  }catch(error){
    if(token===accessToken)status.textContent='Chưa tải được cảnh báo nghi té ngã: '+error.message;
  }finally{fallAlertsPending=false;}
}
function refreshPanel(){return Promise.all([refresh(),refreshPatrolAlerts(),refreshFallAlerts()]);}
$('staffLogin').addEventListener('submit',event=>{
  event.preventDefault();
  const username=$('username').value.trim(),password=$('password').value;
  $('password').value='';
  return signIn(async()=>{
    const credentials=await request('/api/v1/auth/login',{username,password});
    if(credentials.mustChangePassword)throw Error('Đổi mật khẩu trước khi nhận SOS.');
    return credentials.accessToken;
  });
});
$('tokenSignIn').onclick=()=>signIn(()=>{
  const token=$('token').value.trim();
  $('token').value='';
  if(!token)throw Error('Cần access token Staff/Admin.');
  return token;
});
$('signOut').onclick=()=>{if(!room&&!connecting)clearSignIn('Đã thoát trang SOS.');};
$('reloadCallCatalog').onclick=()=>loadManualCatalog(true);
$('robot').onchange=()=>{showManualIncidents('');buttons();};
$('incident').onchange=()=>{
  const selected=manualIncidents.find(row=>row.id===$('incident').value);
  if(selected){selectValue($('robot'),selected.raw.robotId,selected.raw.robotId);showManualIncidents(selected.id);}
  buttons();
};
$('create').onclick=()=>connect(()=>{
  const body={robotId:$('robot').value.trim(),mode:$('mode').value};
  if($('incident').value.trim())body.incidentId=$('incident').value.trim();
  return api('/api/v1/media-sessions',body);
}).catch(e=>message(e.message,true));
$('refresh').onclick=refreshPanel;
$('confirmFall').onclick=()=>reviewOperation(true);
$('showResponseRoute').onclick=()=>reviewOperation(false);
$('fallResolutionNote').oninput=reviewButtons;
$('resolveFall').onclick=()=>finishFall('resolve');
$('dismissFall').onclick=()=>finishFall('false-alarm');
$('video').addEventListener('timeupdate',()=>{
  if(room&&!$('video').requestVideoFrameCallback&&$('video').srcObject){lastFrame=performance.now();reviewButtons();}
});
setInterval(()=>{if(!document.hidden)refreshPanel();},7000);
document.addEventListener('visibilitychange',()=>{if(!document.hidden)refreshPanel();});
$('enableAudio').onclick=()=>room?.startAudio().catch(e=>message(e.message,true));
$('mic').onclick=async()=>{try{if(room)await room.localParticipant.setMicrophoneEnabled(!room.localParticipant.isMicrophoneEnabled,{echoCancellation:true,noiseSuppression:true});}catch(e){message(e.message,true);}};
$('end').onclick=async()=>{try{
  if(current?.mode!=='MONITOR'&&current)await api('/api/v1/media-sessions/'+current.sessionId+'/end',{reason:'STAFF_ENDED'});
  await leave();message('Đã rời phiên.');
}catch(e){message(e.message,true);}};
window.addEventListener('pagehide',()=>{resetEvidence();++connectionGeneration;if(room)room.disconnect();});
const manualLink=new URLSearchParams(location.search);
const requestedIncident=manualLink.get('incidentId'),requestedRobot=manualLink.get('robotId');
function restoreManualLink(){
  if(requestedRobot&&!$('robot').value)selectValue($('robot'),requestedRobot,'Robot từ liên kết · '+requestedRobot);
  if(requestedIncident&&!$('incident').value)selectValue($('incident'),requestedIncident,'Sự cố từ liên kết · '+requestedIncident);
}
restoreManualLink();
authView('');
})();
