// Run in Node with Playwright and local Chromium. All HTTP traffic is mocked.
const assert=require('node:assert/strict'),path=require('node:path');
const {chromium}=require('playwright');
const staticDir=path.resolve(__dirname,'../src/main/resources/static');
const nav=require(path.join(staticDir,'map-navigation.js'));
const workflow=require(path.join(staticDir,'robot-test-workflow.js'));
const robotId='10000000-0000-4000-8000-000000000001',mapId='10000000-0000-4000-8000-000000000002';
const hash='a'.repeat(64),sessionId='10000000-0000-4000-8000-000000000003';
const meta={map_id:mapId,asset_hash:hash,width_px:200,height_px:160,resolution_m_per_pixel:.025,
  origin_x_m:0,origin_y_m:0,origin_yaw_rad:0,frame_id:'map'};
const route={sessionId,mapId,mapAssetHash:hash,frameId:'map',initializationRevision:1,jobId:'j',jobStepId:'s',
             points:[{xM:.7,yM:.7},{xM:1,yM:1}],plannedAt:new Date().toISOString()};
const state={activeJobId:'j',selectedJobStepId:'s',selectedStepType:'MOVE',navigationPlan:route,
  navigationSession:{sessionId,mapId,state:'READY',initialization:{revision:1}}};
assert(nav.shouldPollGuidance(state,meta,false,2000,2000));
assert(!nav.shouldPollGuidance(state,meta,true,4000,4000));
assert(!nav.shouldPollGuidance(state,meta,false,300,4000));
assert(!nav.shouldPollGuidance(state,meta,false,3000,1999));
assert(!nav.shouldPollGuidance({...state,navigationPlan:null},meta,false,5000,5000));
const payload=(speed,angle)=>workflow.body(robotId,{mapId,sessionId},[{kind:'MOVE',mapId,endpointId:robotId}],speed,'box',angle);
assert.equal(payload(.6,.8).maxAngularSpeedRps,.8);
assert.throws(()=>payload(.61,.8));assert.throws(()=>payload(.5,.81));
(async()=>{
 const browser=await chromium.launch({headless:true,...(process.env.MAR_CHROME?{executablePath:process.env.MAR_CHROME}:{})});
 try{
 const page=await browser.newPage({viewport:{width:1350,height:950}});
 const errors=[],writes=[];let session={state:'NONE'},calls=0;
 page.on('pageerror',e=>errors.push(e.message));page.setDefaultTimeout(4000);
 await page.route('**/*',async r=>{
  const req=r.request(),url=new URL(req.url()),p=url.pathname;
  const reply=json=>r.fulfill({json});
  if(p==='/')return r.fulfill({contentType:'text/html',body:'<div id="nav"></div>'});
  if(p.endsWith('/stream'))return r.fulfill({status:503,body:'offline test'});
  if(p.endsWith('/snapshot'))return reply({observedAt:new Date().toISOString(),robot:{robotId},navigationSession:session});
  if(p.endsWith('/navigation-zones'))return reply({mapId,profileAcknowledged:true,zoneCount:0});
  if(p.endsWith('/navigation-guidance')){calls++;return reply({state:'IDLE'});}
  if(p.endsWith('/navigation-session')||p.endsWith('/initialization')){
   const data=req.postDataJSON();writes.push(data);
   session={mapId,sessionId,state:'LOCALIZING',initialization:{mode:data.initializationMode||data.mode,revision:writes.length}};
   return reply(session);
  }
  if(p.endsWith('/image-metadata'))return reply(meta);
  if(p.endsWith('/image.png')){
   const data=await page.evaluate(()=>{const c=document.createElement('canvas');c.width=200;c.height=160;return c.toDataURL().split(',')[1]});
   return r.fulfill({body:Buffer.from(data,'base64'),contentType:'image/png',headers:{'X-Map-Asset-Hash':hash}});
  }
  if(p.endsWith('/'+mapId))return reply({mapId,mapName:'Test',status:'ACTIVE',assetHash:hash});
  if(['/api/v1/rooms','/api/v1/zones','/api/v1/endpoints'].includes(p))return reply({content:[],last:true});
  errors.push(p);return r.abort();
 });
 await page.goto('http://mar.test/');
 await page.addScriptTag({path:path.join(staticDir,'map-navigation.js')});
 await page.evaluate(async({robotId,mapId})=>{
  window.navTest=SavedMapNavigation.mount({element:document.getElementById('nav'),getRobotId:()=>robotId,getToken:()=>'TEST',isMappingActive:()=>false});
  document.getElementById('navMapId').value=mapId;await window.navTest.loadMap();
 },{robotId,mapId});
 await page.click('#navAssign');await page.waitForFunction(()=>window.navTest.state.snapshot?.navigationSession?.state==='LOCALIZING');
 assert.equal(writes[0].initializationMode,'GLOBAL');
 const command=page.locator('#navPiCommand');
 assert(!(await command.textContent()).includes('--fall-monitor'));
 await page.check('#navDemoFlags');
 assert((await command.textContent()).endsWith('--voice-chat --fall-monitor --restricted-monitor'));
 await page.uncheck('#navDemoFlags');
 assert((await command.textContent()).endsWith(sessionId));assert.equal(writes.length,1);
 await page.waitForTimeout(1700);assert.equal(calls,0);
 await page.check('#navSeedMode');
 const canvas=page.locator('#navCanvas');await canvas.scrollIntoViewIfNeeded();
 // Show navigation tools to test the conflict between pan and seed drag.
 await page.evaluate(()=>{document.querySelector('#navMapTools').hidden=false;});
 const box=await canvas.boundingBox();const x=box.x+box.width*.45,y=box.y+box.height*.6;
 await page.mouse.move(x,y);await page.mouse.down();await page.mouse.move(x,y-60,{steps:5});await page.mouse.up();
 await page.click('#navSendSeed');await page.waitForFunction(()=>window.navTest.state.snapshot?.navigationSession?.initialization?.mode==='SEED');
 assert.equal(writes[1].mode,'SEED');assert(Math.abs(writes[1].yawRad-Math.PI/2)<.04);
 assert(writes[1].xM>0&&writes[1].yM>0);
 await page.click('#navGlobal');await page.waitForFunction(()=>window.navTest.state.snapshot?.navigationSession?.initialization?.mode==='GLOBAL');
 assert.equal(writes[2].mode,'GLOBAL');assert(!('xM' in writes[2]));
 assert.deepEqual(errors,[]);assert.equal(calls,0);
 console.log('PASS automatic session, idle REST suppression, manual drag and yaw, GLOBAL override, guidance fallback, speed validation');
 }finally{await browser.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});

