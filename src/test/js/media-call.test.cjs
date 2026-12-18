// Offline viewer checks. Run with node --test src/test/js/media-call.test.cjs
const test=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const vm=require('node:vm');

const source=fs.readFileSync(path.resolve(__dirname,'../../main/resources/static/media-call.js'),'utf8');
const incident={incidentId:'a',robotId:'r',mapId:'m',status:'OPEN',rowVersion:1,xM:null,yM:null};
const located={...incident,xM:0,yM:-1.2,rowVersion:2};
function viewer(){
  const elements={},intervals={},calls=[],labels=[],markers=[],strokes=[];
  const timers=new Map();
  let closed=0,now=1000,timerId=0,boxes=0;
  const ctx={clearRect(){boxes=0;},drawImage(){markers.length=0;strokes.length=0;},beginPath(){this.shape='path'},
    arc(){this.shape='circle'},closePath(){this.shape='diamond'},fill(){markers.push([this.shape,this.fillStyle])},
    moveTo(){},lineTo(){},stroke(){strokes.push(this.strokeStyle)},
    save(){},restore(){},setTransform(){},strokeRect(){boxes++;},fillRect(){},measureText(s){return {width:s.length*7}},
    fillText(text){labels.push(text)}};
  const el=id=>elements[id]??={value:'',checked:true,clientWidth:640,clientHeight:480,videoWidth:640,videoHeight:480,
    addEventListener(){},setAttribute(k,v){this[k]=v;},removeAttribute(k){delete this[k]},getContext:()=>ctx};
  const env={
    RobotDataCatalog:{create:()=>({})},location:{search:''},URLSearchParams,AbortSignal,TextDecoder,
    performance:{now:()=>now},ResizeObserver:class{observe(){}},setInterval:(fn,ms)=>intervals[ms]=fn,
    setTimeout(fn,ms){timers.set(++timerId,{fn,at:now+ms});return timerId;},
    clearTimeout(id){timers.delete(id);},
    document:{getElementById:el,addEventListener(){}},
    window:{addEventListener(){},SavedMapNavigation:{geometry:()=>({}),mapToPixel:(_,x,y)=>({u:x,v:y})}},
    createImageBitmap:async()=>({width:199,height:207,close(){closed++}}),
    async fetch(url){
      calls.push(url);
      if(url.endsWith('/image.png'))return {ok:true,headers:{get:()=>'hash'},blob:async()=>({})};
      let value;
      if(url.endsWith('/image-metadata'))value={map_id:'m',asset_hash:'hash',width_px:199,height_px:207};
      else if(url.endsWith('/a'))value=env.latest;
      else value={mapId:'m',mapAssetHash:'hash',robotObservationLocation:{xCm:20,yCm:10},
        status:'PREVIEW',...(env.latest.xM===null?{}:{patientLocation:{xCm:0,yCm:-120},cameraRangeM:.592}),
        ...(url.endsWith('/response-route')&&env.latest.xM!==null?
          {status:'FOUND',points:[{xCm:0,yCm:0},{xCm:0,yCm:-120}],distanceCm:120,destinationBasis:'PATIENT_RGBD'}:{}),
        ...env.route};
      return {ok:true,json:async()=>value};
    }
  };
  // Export only inside the isolated test VM. The shipped script exposes no test hooks.
  vm.runInNewContext(source.replace(/\}\)\(\);\s*$/, `
    accessToken='offline';room={};lastFrame=performance.now();
    window.api={selectFall,drawResponseRoute,syncFallReview,clearReview,receiveOverlay,drawOverlay,resetOverlaySource};
    window.api.listAs=staff=>{room=null;staffSignedIn=staff;return refresh()};
    window.api.setStaff=staff=>{staffSignedIn=staff};
  })();`),env);
  return {...env.window.api,el,labels,markers,strokes,intervals,calls,env,closed:()=>closed,boxes:()=>boxes,
    advance(t){
      now+=t;
      for(const [id,timer] of [...timers])if(timer.at<=now&&timers.delete(id))timer.fn();
    }};
}

test('admin can open an authenticated photo arriving after the map, without unlocking confirmation',async()=>{
  const v=viewer(),revoked=[],path='/api/v1/emergency-incidents/a/snapshot';
  v.env.URL={createObjectURL:()=> 'blob:review',revokeObjectURL:url=>revoked.push(url)};
  v.env.latest=located;
  v.selectFall(located);await v.drawResponseRoute(located);
  assert.equal(v.el('fallEvidence').hidden,true);
  const before=v.calls.length;
  const latest={...located,sourceEvidenceRef:path,rowVersion:3};
  await v.syncFallReview(latest);
  assert.equal(v.el('fallEvidence').hidden,false);
  assert.equal(v.calls.length,before);
  let sent;
  v.env.fetch=async(url,opts)=>{
    sent={url,opts};
    return {ok:true,headers:{get:()=> 'image/jpeg'},blob:async()=>({})};
  };
  await v.el('toggleEvidence').onclick();
  assert.equal(sent.url,path);
  assert.equal(sent.opts.headers.Authorization,'Bearer offline');
  assert.equal(sent.opts.cache,'no-store');
  assert.equal(sent.opts.redirect,'error');
  assert.equal(v.el('fallPhoto').src,'blob:review');
  assert.equal(v.el('confirmFall').disabled,true);
  v.clearReview();
  assert.deepEqual(revoked,['blob:review']);
  assert.equal(v.el('fallPhoto').src,undefined);
  assert.equal(v.el('fallEvidence').hidden,true);
});

test('no staff or external requests, late JPEG cannot appear under another incident',async()=>{
  const v=viewer(),photo={...incident,sourceEvidenceRef:'/api/v1/emergency-incidents/a/snapshot'};
  v.setStaff(true);v.selectFall(photo);
  assert.equal(v.el('fallEvidence').hidden,true);
  await v.el('toggleEvidence').onclick();
  v.setStaff(false);v.selectFall({...incident,sourceEvidenceRef:'https://example.invalid/snapshot'});
  assert.equal(v.el('fallEvidence').hidden,true);
  await v.el('toggleEvidence').onclick();
  assert.deepEqual(v.calls,[]);
  let created=false;
  v.env.URL={createObjectURL(){created=true;}};
  v.env.fetch=async()=>({ok:true,headers:{get:()=> 'image/jpeg'},blob:async()=>({})});
  v.selectFall(photo);
  const request=v.el('toggleEvidence').onclick();
  v.selectFall({...incident,incidentId:'b'});
  await request;
  assert.equal(created,false);
  assert.equal(v.el('fallPhoto').hidden,true);
});

test('only staff can decline a ringing incident and declining leaves the incident open',async()=>{
  const v=viewer();
  const node=()=>({children:[],append(...args){this.children.push(...args);},replaceChildren(){this.children=[];}});
  v.env.document.createElement=node;
  Object.assign(v.el('sessions'),node());
  const ringing={sessionId:'s',mode:'ASSIST',incidentId:'i',state:'RINGING'};
  const calls=[];
  v.env.fetch=async(url,opts)=>{
    calls.push([opts.method,url]);
    return {ok:true,json:async()=>opts.method==='GET'
      ? [ringing,{...ringing,state:'ACTIVE'},{...ringing,incidentId:null}]
      : {state:'ENDED',endReason:'STAFF_DECLINED'}};
  };
  await v.listAs(false);
  assert.equal(v.el('sessions').children[0].children.length,2);
  await v.listAs(true);
  const rows=v.el('sessions').children;
  assert.deepEqual(rows.map(row=>row.children.length),[3,2,2]);
  const decline=rows[0].children[2];
  await Promise.all([decline.onclick(),decline.onclick()]);
  assert.deepEqual(calls.filter(([method])=>method==='POST'),[['POST','/api/v1/media-sessions/s/decline']]);
});

test('authenticated overlays display range and map quality independently, and expire',()=>{
  const v=viewer(),session={sessionId:'s',robotId:'r'};
  const box={track_id:3,bbox:[.2,.2,.5,.6],confidence:.75,subject:'DOLL',state:'PERSON_ON_FLOOR',
    joints:[[5,.3,.4],[6,.4,.4]]};
  function receive(seq,depth,identity='robot-r'){
    const payload=Buffer.from(JSON.stringify({v:1,media_session_id:'s',seq,width:640,height:480,
      status:'OK',detections:[{...box,...depth}]}));
    v.receiveOverlay(payload,{identity},'mar.ai.overlay.v1',session);
  }
  receive(1,{},'other');
  assert.deepEqual(v.labels,[]);
  receive(1,{depth_m:.592,range_quality:'MEASURED',map_quality:'UNAVAILABLE'});
  assert.match(v.labels[0],/Ken.*75%.*2\/17/);
  assert.equal(v.labels[1],'Độ sâu 0,59 m · Chưa có tọa độ Ken');
  receive(2,{depth_m:.75,range_quality:'ESTIMATED'});
  assert.equal(v.labels.at(-1),'Độ sâu ước tính 0,75 m');
  receive(3,{range_quality:'UNAVAILABLE'});
  assert.equal(v.labels.at(-1),'Chưa đo được độ sâu');
  receive(4,{});
  assert.match(v.labels.at(-1),/Ken.*khớp/);
  for(const [seq,method,joints,title] of [[5,'KEN_JOINT_CLUSTER',[[5,.3,.4]],/Mức 2.*một khớp/],
      [6,'KEN_BOX_CLUSTER',[],/Mức 3.*khung nhận diện/]]){
    receive(seq,{joints,depth_m:.71,range_quality:'ESTIMATED',map_quality:'ESTIMATED',estimate_method:method});
    assert.match(v.labels.at(-3),/Ken.*Nghi nằm trên sàn/);
    assert.match(v.labels.at(-2),/Độ sâu ước tính 0,71 m · Vị trí ước tính/);
    assert.match(v.labels.at(-1),title);
  }
  receive(7,{depth_m:.74,map_quality:'VERIFIED',range_quality:'MEASURED',estimate_method:'KEN_BOX_CLUSTER'});
  assert.match(v.labels.at(-1),/Độ sâu 0,74 m · Đã định vị/);
  v.advance(3100);v.drawOverlay();
  assert.match(v.el('overlayStatus').textContent,/Đang chờ/);
});

function liveViewer(){
  const v=viewer(),map_id='42ed0d96-7814-4c96-9e06-e530c3d109c3',map_asset_hash='a'.repeat(64);
  v.env.window.SavedMapNavigation=require('../../main/resources/static/map-navigation.js');
  const metadata={map_id,asset_hash:map_asset_hash,width_px:199,height_px:207,
    origin_x_m:-2,origin_y_m:-6,origin_yaw_rad:0,resolution_m_per_pixel:.025,frame_id:'map'};
  v.env.fetch=async url=>{
    v.calls.push(url);
    if(url.endsWith('/image.png'))return {ok:true,headers:{get:()=>map_asset_hash},blob:async()=>({})};
    return {ok:true,json:async()=>metadata};
  };
  const session={sessionId:'s',robotId:'r'};
  const detection={track_id:3,bbox:[.2,.2,.5,.6],confidence:.9,subject:'DOLL',state:'PERSON',
    range_quality:'MEASURED',depth_m:1.28,map_quality:'VERIFIED',map_id,map_asset_hash,
    map_x_m:0,map_y_m:-4.33,zone_status:'INSIDE'};
  let seq=0;
  return {...v,send:(fields={},status='OK',timing={})=>{
    const payload=Buffer.from(JSON.stringify({v:1,media_session_id:'s',seq:++seq,width:640,height:480,
      status,detections:fields?[{...detection,...fields}]:[],...timing}));
    v.receiveOverlay(payload,{identity:'robot-r'},'mar.ai.overlay.v1',session);
  }};
}

test('a missing next result clears the camera and live position within 1s without polling',()=>{
  const v=liveViewer();
  v.send({map_quality:'UNAVAILABLE'});
  v.advance(999);
  assert.equal(v.boxes(),1);
  assert.equal(v.el('livePositions').hidden,false);
  v.advance(1);
  assert.equal(v.boxes(),0);
  assert.equal(v.el('livePositions').hidden,true);
  assert.equal(v.calls.length,0);
});

test('frame age spent on Pi reduces time left to draw without comparing viewer and Pi clocks',()=>{
  const v=liveViewer();
  const send=(frame_age_ms,second)=>v.send({map_quality:'UNAVAILABLE'},'OK',
    {captured_at:'2001-01-01T12:00:0'+second+'Z',frame_age_ms});
  send(1200,1);
  v.advance(299);assert.equal(v.boxes(),1);
  v.advance(1);assert.equal(v.boxes(),0);
  for(const age of [1500,2000,-1,0.5,'3',null]){
    send(age,2);assert.equal(v.boxes(),0);
  }
  send(100,3);
  v.advance(1000);assert.equal(v.boxes(),0);
  assert.equal(v.calls.length,0);
});

test('depth corrections cannot renew, revive or reorder boxes, while a new stream can restart',()=>{
  const v=liveViewer(),fields={map_quality:'UNAVAILABLE'};
  const first={captured_at:'2026-12-18T10:01:00.000Z'},second={captured_at:'2026-12-18T10:01:00.125Z'};
  v.send(fields,'OK',first);
  v.advance(800);
  v.send({...fields,depth_m:.88},'OK',first);
  assert.match(v.el('liveDetails').textContent,/0,88 m/);
  v.advance(200);assert.equal(v.boxes(),0);
  v.send(fields,'OK',first);assert.equal(v.boxes(),0);
  v.send(fields,'OK',second);assert.equal(v.boxes(),1);
  v.send(null,'OK',second);assert.equal(v.boxes(),0);
  assert.equal(v.el('livePositions').hidden,true);
  for(const stamp of [first,second,{captured_at:'invalid'}]){
    v.send(fields,'OK',stamp);assert.equal(v.boxes(),0);
  }
  v.resetOverlaySource();
  v.send(fields,'OK',{...first,seq:1});assert.equal(v.boxes(),1);
  v.advance(600);
  v.send(fields,'OK',{...second,seq:2});
  v.advance(400);assert.equal(v.boxes(),1);
  v.send(null,'PAUSED',{seq:3});assert.equal(v.boxes(),0);
  assert.equal(v.calls.length,0);
});

test('live positions reuse a verified map and track the latest point independently of SOS',async()=>{
  const v=liveViewer();
  v.send();v.send({map_x_m:1.01,zone_status:'VERIFYING'});
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(v.el('liveMap').hidden,false);
  assert.match(v.el('liveDetails').textContent,/Ken #3.*1,28 m.*Đang xác minh vùng cấm.*X 1,01 m · Y -4,33 m/);
  assert.deepEqual(v.markers,[['circle','#075da8']]);
  v.send();
  assert.match(v.el('liveDetails').textContent,/Trong vùng cấm.*X 0,00 m/);
  v.send({map_reason:'HIPS',range_quality:'MEASURED'});
  assert.match(v.el('liveDetails').textContent,/Trong vùng cấm · theo hai hông/);
  v.send({map_reason:'FEET'});
  assert.match(v.el('liveDetails').textContent,/Trong vùng cấm · theo hai mắt cá/);
  v.send({map_reason:'HIPS',range_quality:'ESTIMATED'});
  assert.doesNotMatch(v.el('liveDetails').textContent,/Trong vùng cấm/);
  v.send({map_quality:'ESTIMATED',zone_status:'INSIDE'});
  assert.match(v.el('liveDetails').textContent,/Vị trí ước tính.*Chưa xác minh vùng cấm/);
  assert.deepEqual(v.markers,[['diamond','#7c3aed']]);
  v.send({map_quality:'ESTIMATED',map_reason:'JOINT',zone_status:'VERIFYING'});
  assert.match(v.el('liveDetails').textContent,/Nghi vào vùng cấm · theo thân/);
  v.send({map_quality:'ESTIMATED',map_reason:'BOX',zone_status:'VERIFYING'});
  assert.match(v.el('liveDetails').textContent,/Nghi vào vùng cấm · theo khung/);
  v.send({map_quality:'ESTIMATED',map_id:null,map_reason:'BOX',zone_status:'VERIFYING'});
  assert.doesNotMatch(v.el('liveDetails').textContent,/Nghi vào vùng cấm/);
  v.send({map_quality:'UNAVAILABLE',map_reason:'NO_POSE'});
  assert.equal(v.el('liveMap').hidden,true);
  assert.match(v.el('liveDetails').textContent,/Chờ vị trí robot/);
  assert.doesNotMatch(v.el('liveDetails').textContent,/Y -4,33|Trong vùng cấm/);
  v.send({zone_status:'OUTSIDE'});
  assert.match(v.el('liveDetails').textContent,/Ngoài vùng cấm/);
  assert.equal(v.el('liveMap').hidden,false);
  assert.equal(v.calls.length,2);
  assert.ok(v.calls.every(path=>path.startsWith('/api/v1/maps/')));
  v.send(null);
  assert.equal(v.el('livePositions').hidden,true);
  v.send();v.send(null,'PAUSED');
  assert.equal(v.el('livePositions').hidden,true);
  v.send();v.advance(3100);v.drawOverlay();
  assert.equal(v.el('livePositions').hidden,true);
  assert.equal(v.el('liveDetails').textContent,'');
});

test('invalid and stale map packets never publish a marker or trigger repeated downloads',async()=>{
  const v=liveViewer();
  v.send({map_id:'../invalid'});v.send({map_x_m:null});
  assert.deepEqual(v.calls,[]);
  v.send({map_asset_hash:'b'.repeat(64)});
  await new Promise(resolve=>setImmediate(resolve));
  v.send({map_asset_hash:'b'.repeat(64)});
  assert.equal(v.calls.length,2);
  assert.equal(v.el('liveMap').hidden,true);
  assert.match(v.el('liveMapStatus').textContent,/phiên bản/);
  assert.equal(v.el('reloadLiveMap').hidden,false);
  v.el('reloadLiveMap').onclick();
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(v.calls.length,4);
  v.send({map_y_m:-90});
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(v.el('reloadLiveMap').hidden,true);
  assert.equal(v.el('liveMap').hidden,true);
  assert.match(v.el('liveMapStatus').textContent,/ngoài ảnh/);
  assert.deepEqual(v.markers,[]);
  const stale=liveViewer();
  stale.send();stale.advance(3100);
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(stale.el('livePositions').hidden,true);
  assert.deepEqual(stale.markers,[]);
});

for(const status of ['OPEN','ACKNOWLEDGED','IN_PROGRESS']){
  test(status+' camera only → estimated from depth → verified, with no route to the estimate',async()=>{
    const v=viewer(),first={...incident,status};
    v.env.latest=first;v.selectFall(first);await v.drawResponseRoute(first);
    assert.deepEqual(v.markers,[['circle','#d87800']]);
    const stamp='2026-12-13T12:42:33Z';
    v.env.route={estimatedPatientLocation:{xCm:0,yCm:-78},estimatedCapturedAt:stamp,estimatedRangeM:.785,
      estimateMethod:'KEN_BOX_CLUSTER',status:'UNAVAILABLE',reason:'PATIENT_LOCATION_UNAVAILABLE'};
    v.env.latest={...first,rowVersion:2};
    await v.syncFallReview(v.env.latest);
    assert.deepEqual(v.markers,[['circle','#d87800'],['diamond','#7c3aed']]);
    assert.match(v.el('routeStatus').textContent,/Ken ước tính .*hình thoi tím.*Mức 3.*khung nhận diện.*0,79 m/);
    assert.equal(v.el('responseMap')['aria-label'],v.el('routeStatus').textContent);
    assert.ok(v.el('routeStatus').textContent.endsWith(new Date(stamp).toLocaleTimeString('vi-VN')));
    assert.equal(v.el('showResponseRoute').hidden,true);
    // Even an inconsistent upstream FOUND cannot draw a route to an estimate.
    v.env.route={...v.env.route,estimateMethod:'KEN_JOINT_CLUSTER',estimatedRangeM:.712,status:'FOUND',
      destinationBasis:'PATIENT_RGBD',points:[{xCm:0,yCm:0},{xCm:0,yCm:-78}]};
    v.env.latest={...first,rowVersion:3};
    await v.syncFallReview(v.env.latest);
    assert.match(v.el('routeStatus').textContent,/Mức 2.*một khớp.*0,71 m/);
    assert.doesNotMatch(v.el('routeStatus').textContent,/Phòng SOS|người \(đỏ\)/);
    assert.ok(!v.strokes.includes('#065fd4'));
    // Keep stale estimate fields to ensure verified patient locations win.
    v.env.route={estimatedPatientLocation:v.env.route.estimatedPatientLocation,estimateMethod:'KEN_BOX_CLUSTER',estimatedRangeM:.777};
    v.env.latest={...located,status,rowVersion:4};
    await v.syncFallReview(v.env.latest);
    assert.deepEqual(v.markers,[['circle','#d87800'],['circle','#af1717']]);
    assert.equal(v.strokes.includes('#065fd4'),status==='IN_PROGRESS');
    assert.equal(v.el('showResponseRoute').hidden,status!=='IN_PROGRESS');
    assert.doesNotMatch(v.el('routeStatus').textContent,/ước tính|tím|0,78 m/);
    assert.equal(v.calls.filter(url=>url.endsWith('/image.png')).length,1);
  });
  test(status+' updates the selected incident after a depth fix, reusing one verified image',async()=>{
    const v=viewer();
    const first={...incident,status},fixed={...located,status};
    v.env.latest=first;v.selectFall(first);await v.drawResponseRoute(first);
    assert.match(v.el('routeStatus').textContent,/Chưa xác định/);
    const initial=v.calls.length;
    await v.syncFallReview({...first});
    assert.equal(v.calls.length,initial);
    v.env.latest=fixed;
    v.intervals[1500]();v.intervals[1500]();
    await new Promise(resolve=>setImmediate(resolve));
    assert.equal(v.calls.length,initial+2);
    assert.ok(v.calls.at(-1).endsWith(status==='IN_PROGRESS'?'/response-route':'/location'));
    assert.equal(v.calls.filter(url=>url.endsWith('/image.png')).length,1);
    assert.match(v.el('routeStatus').textContent,/Độ sâu 0,59 m/);
    if(status==='IN_PROGRESS')assert.match(v.el('routeStatus').textContent,/Phòng SOS/);
    v.intervals[1500]();await v.syncFallReview(first);
    assert.equal(v.calls.length,initial+2);
    await v.syncFallReview({...fixed,status:'CLOSED',rowVersion:3});
    assert.equal(v.el('fallReview').hidden,true);
    assert.equal(v.closed(),1);
  });
}

test('legacy estimate and malformed coordinates never create a verified destination',async()=>{
  const v=viewer();
  v.env.latest=incident;v.env.route={estimatedPatientLocation:{xCm:-5,yCm:10},patientLocation:{xCm:null,yCm:10}};
  v.selectFall(incident);await v.drawResponseRoute(incident);
  assert.deepEqual(v.markers,[['circle','#d87800'],['diamond','#7c3aed']]);
  assert.match(v.el('routeStatus').textContent,/Vị trí ước tính/);
  assert.doesNotMatch(v.el('routeStatus').textContent,/Mức|Ken|người \(đỏ\)/);
  v.env.route={estimatedPatientLocation:{xCm:55,yCm:undefined}};
  await v.syncFallReview({...incident,rowVersion:2});
  assert.deepEqual(v.markers,[['circle','#d87800']]);
  assert.match(v.el('routeStatus').textContent,/Chưa xác định/);
});

test('late responses cannot revive a dismissed review, and rapid checks are bounded',async()=>{
  const v=viewer();v.env.latest=incident;v.selectFall(incident);await v.drawResponseRoute(incident);
  v.advance(16000);const before=v.calls.length;v.intervals[1500]();
  assert.equal(v.calls.length,before);
  v.env.latest=located;const pending=v.syncFallReview();v.clearReview();await pending;
  assert.equal(v.el('fallReview').hidden,true);
  assert.equal(v.calls.length,before+1);
});
