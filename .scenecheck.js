const d2r=Math.PI/180;
const tan=d=>Math.tan(d*d2r);
const a2d=x=>Math.atan(x)*180/Math.PI;
const ovs=1.28,fov=47.5;
console.log('tan(23.75)=',tan(fov/2).toFixed(6));
console.log('visHalfCoeff=',(tan(fov/2)/ovs).toFixed(6));
console.log('clamp half deg=',a2d(tan(fov/2)/ovs).toFixed(3),'full=',(2*a2d(tan(fov/2)/ovs)).toFixed(3));
console.log('halfW d=3 deg62=',(3*tan(31)).toFixed(4),' visHalf=',(3*tan(fov/2)/ovs).toFixed(4));
console.log('threshold d=',(1.8026/(tan(fov/2)/ovs)).toFixed(3));
const wallDeg=z=>2*Math.atan2(1.803,z)*180/Math.PI;
console.log('wallScreenDeg 3/4.5/2=',wallDeg(3).toFixed(3),wallDeg(4.5).toFixed(3),wallDeg(2).toFixed(3));
for(const d of [2,2.16,2.4,3,4,4.5,5,5.245,6]){
  const wantHalf=Math.atan2(1.803,d)*180/Math.PI;
  const maxHalf=a2d(tan(fov/2)/ovs);
  const world=1.803;
  const cap=d*tan(fov/2)/ovs;
  const old=Math.min(world,cap);
  const newH= wantHalf>maxHalf ? world*(tan(maxHalf*d2r)/tan(wantHalf*d2r)) : world;
  console.log('d='+d,'world='+world.toFixed(3),'cap='+cap.toFixed(4),'old='+old.toFixed(4),'angOld='+(2*a2d(old/d)).toFixed(2),'new='+newH.toFixed(4),'angNew='+(2*a2d(newH/d)).toFixed(2));
}
console.log('--- dolly scene ---');
for(const S of [2,2.4,3,4,5,6]){
  const dolly=S-3;
  const wd=3+dolly;
  console.log('S='+S,'dolly='+dolly,'wallDist='+wd.toFixed(2),'angWallWorld1.803='+(2*a2d(1.803/wd)).toFixed(2),'angWallFixedHalf='+(2*a2d(1.0313/wd)).toFixed(2),'leftPanelAng='+(2*a2d(0.46/(2.22+dolly))).toFixed(2),'dockAng='+(2*a2d(0.81/(2.16+dolly))).toFixed(2));
}
console.log('--- 2D c mapping c=0.72*3/S ---');
for(const S of [2,2.4,3,4,5,6]) console.log('S='+S,'c='+(0.72*3/S).toFixed(3));
console.log('--- FOV to zoom ---');
for(const k of [0.8,1,1.2,1.5]){ const half=a2d(tan(fov/2)/k); console.log('k='+k,'fov='+(2*half).toFixed(2)); }

