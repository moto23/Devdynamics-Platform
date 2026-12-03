import { BufferGeometry, Float32BufferAttribute, LineSegments, OrthographicCamera, Scene, ShaderMaterial, WebGLRenderer } from 'three';

// Each vertex is a sample along one strand of a torus knot.
export function mountFlow(canvas: HTMLCanvasElement) {
  const renderer = new WebGLRenderer({ canvas, alpha: true, antialias: true, powerPreference: 'low-power' });
  const geometry = new BufferGeometry();
  const samples: number[] = [];
  for (let strand = 0; strand < 46; strand++) {
    for (let i = 0; i < 180; i++) {
      samples.push(i * Math.PI / 90, strand, 0, (i + 1) * Math.PI / 90, strand, 0);
    }
  }
  geometry.setAttribute('position', new Float32BufferAttribute(samples, 3));
  const uniforms = { clock: { value: 0 }, tilt: { value: 0 } };
  const material = new ShaderMaterial({ transparent: true, depthWrite: false, uniforms,
    vertexShader: `
      uniform float clock, tilt;
      varying float strand, phase, depth;
      void main(){
        float t=position.x, b=position.y*3.14159/23., pulse=sin(clock*.33)*.14;
        float r=1.46+.6*cos(3.*t+pulse)+.16*cos(b+4.*t);
        float x=r*cos(2.*t), y=r*sin(2.*t), z=.65*sin(3.*t+pulse)+.17*sin(b+4.*t);
        float a=sin(clock*.17)*.11+tilt*.13;
        vec2 xy=mat2(cos(a),sin(a),-sin(a),cos(a))*vec2(x,y);
        depth=z; phase=t; strand=position.y;
        gl_Position=projectionMatrix*vec4(.92*xy.x-.22*xy.y+.23*z,.29*xy.x+.65*xy.y+.78*z,-1.,1.);
      }`,
    fragmentShader: `
      uniform float clock; varying float strand, phase, depth;
      void main(){
        vec3 ink=strand<30.?vec3(.67,.89,.62):(strand<40.?vec3(.64,.73,.87):vec3(.86,.68,.47));
        float signal=pow(max(0.,cos(phase*2.-clock*.6+strand*.014)),12.);
        gl_FragColor=vec4(mix(ink,vec3(.94,1.,.89),signal*.6),.42+.18*depth+.32*signal);
      }` });
  const scene = new Scene(); const lines = new LineSegments(geometry, material);
  lines.frustumCulled = false; scene.add(lines);
  const camera = new OrthographicCamera(-2.5,2.5,2.3,-2.3,.1,10);
  let frame = 0, last = 0, desiredTilt = 0;
  function resize() {
    const {width,height} = canvas.getBoundingClientRect();
    renderer.setPixelRatio(Math.min(devicePixelRatio, width < 500 ? 1.25 : 1.6));
    renderer.setSize(width,height,false);
    const aspect = width / Math.max(1,height);
    camera.top = Math.max(2.3,2.5/aspect); camera.bottom=-camera.top;
    camera.right = camera.top*aspect; camera.left=-camera.right; camera.updateProjectionMatrix();
    renderer.render(scene,camera);
  }
  const observer = new ResizeObserver(resize); observer.observe(canvas); resize();
  function tick(now:number) {
    frame=requestAnimationFrame(tick);
    if(now-last<32) return;
    uniforms.clock.value += Math.min((now-last)/1000,.05); last=now;
    uniforms.tilt.value += (desiredTilt-uniforms.tilt.value)*.08;
    renderer.render(scene,camera);
  }
  function play(on:boolean) {
    if(on && !frame) {last=performance.now();frame=requestAnimationFrame(tick);}
    if(!on && frame) {cancelAnimationFrame(frame);frame=0;}
  }
  return {play, point:(x:number)=>{desiredTilt=Math.max(-1,Math.min(1,x));},
    dispose(){play(false); observer.disconnect(); geometry.dispose(); material.dispose(); renderer.dispose();}};
}
