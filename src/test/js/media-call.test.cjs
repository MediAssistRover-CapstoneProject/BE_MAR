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
  const elements={},intervals={},calls=[],labels=[];
  let closed=0,now=1000;
  const ctx={clearRect(){},drawImage(){},beginPath(){},arc(){},fill(){},moveTo(){},lineTo(){},stroke(){},
    save(){},restore(){},setTransform(){},strokeRect(){},fillRect(){},measureText(s){return {width:s.length*7}},
    fillText(text){labels.push(text)}};
  const el=id=>elements[id]??={value:'',checked:true,clientWidth:640,clientHeight:480,videoWidth:640,videoHeight:480,
    addEventListener(){},setAttribute(){},getContext:()=>ctx};
  const env={
    RobotDataCatalog:{create:()=>({})},location:{search:''},URLSearchParams,AbortSignal,TextDecoder,
    performance:{now:()=>now},ResizeObserver:class{observe(){}},setInterval:(fn,ms)=>intervals[ms]=fn,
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
          {status:'FOUND',points:[{xCm:0,yCm:0},{xCm:0,yCm:-120}],distanceCm:120,destinationBasis:'PATIENT_RGBD'}:{})};
      return {ok:true,json:async()=>value};
    }
  };
  // Export only inside the isolated test VM. The shipped script exposes no test hooks.
  vm.runInNewContext(source.replace(/\}\)\(\);\s*$/, `
    accessToken='offline';room={};lastFrame=performance.now();
    window.api={selectFall,drawResponseRoute,syncFallReview,clearReview,receiveOverlay,drawOverlay};
  })();`),env);
  return {...env.window.api,el,labels,intervals,calls,env,closed:()=>closed,advance:t=>{now+=t}};
}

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
  assert.equal(v.labels[1],'Độ sâu 0,59 m · Chưa định vị');
  receive(2,{depth_m:.75,range_quality:'ESTIMATED'});
  assert.equal(v.labels.at(-1),'Độ sâu ước tính 0,75 m');
  receive(3,{range_quality:'UNAVAILABLE'});
  assert.equal(v.labels.at(-1),'Chưa đo được độ sâu');
  receive(4,{});
  assert.match(v.labels.at(-1),/Ken.*khớp/);
  v.advance(3100);v.drawOverlay();
  assert.match(v.el('overlayStatus').textContent,/Đang chờ/);
});

for(const status of ['OPEN','ACKNOWLEDGED','IN_PROGRESS']){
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

test('late responses cannot revive a dismissed review, and rapid checks are bounded',async()=>{
  const v=viewer();v.env.latest=incident;v.selectFall(incident);await v.drawResponseRoute(incident);
  v.advance(16000);const before=v.calls.length;v.intervals[1500]();
  assert.equal(v.calls.length,before);
  v.env.latest=located;const pending=v.syncFallReview();v.clearReview();await pending;
  assert.equal(v.el('fallReview').hidden,true);
  assert.equal(v.calls.length,before+1);
});
