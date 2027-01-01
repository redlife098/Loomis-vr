package com.loomis.stream

object Shaders {
    /** Full-screen triangle strip; vP = -1..1 */
    const val SCREEN_V = """#version 300 es
in vec2 aPos; out vec2 vP;
void main(){ vP = aPos*2.0; gl_Position = vec4(aPos*2.0, 0.0, 1.0); }"""

    private const val EQUIRECT = """
const float PI = 3.14159265;
vec2 equirect(vec3 d){ return vec2(atan(d.x, -d.z)/(2.0*PI)+0.5, asin(clamp(d.y,-1.0,1.0))/PI+0.5); }
"""

    /**
     * Samples the generated environment (equirectangular texture) by view direction.
     * Real-world camera (uCamera==1):
     *  - uEnv / uCamRel: the newest camera frame, placed at the head pose of the moment it was captured, so the
     *    picture stays where it was seen instead of sliding with the head while the camera catches up.
     *  - The picture is drawn from that one frame only, with a soft edge in the frame's own space. There is no
     *    second frame and no moving window, so the view cannot creep or slide while the head is still.
     * With the pose identity it is the plain head-locked picture (also used for the bitmap fallback).
     */
    const val SKY_F = """#version 300 es
precision highp float;
in vec2 vP; out vec4 o;
uniform sampler2D uEnv; uniform mat4 uHead; uniform vec4 uTan; uniform float uFade; uniform int uCamera; uniform vec2 uCamTan;
uniform mat4 uCamRel; uniform float uBrightness; uniform float uYawOffset;
$EQUIRECT
void main(){
  vec2 t = mix(uTan.xy, uTan.zw, vP*0.5+0.5);
  float br = max(uBrightness, 0.05);
  if(uCamera==1){
    // Plain real-world camera with time warp: the newest frame is drawn from the head pose of the moment it was
    // captured, so the room stays where it is while the camera catches up and nothing slides on its own.
    vec3 ray = normalize(vec3(t,-1.0));
    vec3 r = mat3(uCamRel)*ray;
    vec2 uv = r.xy/max(-r.z,0.05)/uCamTan*0.5+0.5;
    // Soft edge in the frame's own space (no second frame, no moving window).
    vec2 e = smoothstep(vec2(0.0), vec2(0.035), uv)*smoothstep(vec2(0.0), vec2(0.035), 1.0-uv);
    float side = smoothstep(0.05, 0.25, -r.z);
    vec3 rgb = textureLod(uEnv, vec2(uv.x,1.0-uv.y), 0.0).rgb;
    o = vec4(rgb*e.x*e.y*side*uFade*br, 1.0);
  } else {
    vec3 d = normalize(mat3(uHead)*vec3(t,-1.0));
    if(abs(uYawOffset)>0.001){
      float cs = cos(uYawOffset), sn = sin(uYawOffset);
      d = vec3(d.x*cs - d.z*sn, d.y, d.x*sn + d.z*cs);
    }
    vec4 c = textureLod(uEnv, equirect(d), 0.0);
    if(uCamera==2 && c.a<0.99){
      // Not looked at yet: soft fill from surrounding colors (alpha = how much is known).
      vec2 uv = equirect(d);
      for(float l=4.0;l<11.5;l+=1.5){ vec4 s = textureLod(uEnv, uv, l); c += (1.0-c.a)*s*min(1.0,0.35+s.a); }
      c.rgb = mix(vec3(0.16,0.165,0.18), c.rgb/max(c.a,0.004), smoothstep(0.0,0.05,c.a));
    }
    o = vec4(c.rgb*uFade*br, 1.0);
  }
}"""

    /** Paints the live camera frame into the surround texture using the direction it was captured from. */
    const val ROOM_F = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vP; out vec4 o; uniform samplerExternalOES uTex; uniform mat4 uLive; uniform vec4 uLens;
void main(){
  float az=vP.x*3.14159265, el=vP.y*1.57079633; vec3 d=vec3(sin(az)*cos(el),sin(el),-cos(az)*cos(el));
  vec3 v = transpose(mat3(uLive))*d; if(v.z>-0.05) discard;
  vec2 p = vec2(uLens.z+uLens.x*v.x/-v.z, uLens.w-uLens.y*v.y/-v.z);
  vec2 e = smoothstep(vec2(0.0),vec2(0.06),p)*smoothstep(vec2(0.0),vec2(0.06),1.0-p);
  float a = e.x*e.y; if(a<=0.0) discard;
  o = vec4(texture(uTex,p).rgb*a, a); // premultiplied alpha
}"""

    /** What the camera sees right now, at full sharpness without the intermediate texture. Only the camera's quad is drawn. */
    const val LIVE_V = """#version 300 es
in vec2 aPos; out vec2 vT; uniform mat4 uViewProj, uLive; uniform vec4 uLens; uniform vec3 uEye;
void main(){
  vec2 p = aPos+0.5; vT = p;
  // Camera direction of the texel; a flat sheet far away (almost at infinity).
  vec3 d = mat3(uLive)*vec3((p.x-uLens.z)/uLens.x, (uLens.w-p.y)/uLens.y, -1.0);
  gl_Position = uViewProj*vec4(uEye+d*20.0, 1.0);
}"""
    const val LIVE_F = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vT; out vec4 o; uniform samplerExternalOES uTex; uniform float uFade;
void main(){
  vec2 e = smoothstep(vec2(0.0),vec2(0.03),vT)*smoothstep(vec2(0.0),vec2(0.03),1.0-vT);
  o = vec4(texture(uTex,vT).rgb*uFade, e.x*e.y);
}"""

    /** Small copy of the camera texture for hand tracking; rotated 180 degrees if needed. */
    const val HAND_F = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
in vec2 vP; out vec4 o; uniform samplerExternalOES uTex; uniform int uFlip;
void main(){ vec2 t = vP*0.5+0.5; if(uFlip==1) t = 1.0-t; o = vec4(texture(uTex,t).rgb,1.0); }"""

    /**
     * Plain real-world camera without CPU copies: copies the preview buffer (external texture from a SurfaceTexture)
     * into the camera texture. uTexM brings the buffer to the device's natural orientation, uRot applies the display
     * rotation. Written upside down on purpose: texture v = 0 then holds the top of the picture, the same layout
     * GLUtils.texImage2D gives the bitmap texture, so the rest of the renderer works unchanged.
     */
    const val CAM_F = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vP; out vec4 o; uniform samplerExternalOES uTex; uniform mat4 uTexM; uniform mat2 uRot;
void main(){
  vec2 d = vec2(vP.x, -vP.y)*0.5;
  o = vec4(texture(uTex, (uTexM*vec4(uRot*d+0.5, 0.0, 1.0)).xy).rgb, 1.0);
}"""

    /**
     * Copies a video frame (external texture, transform matrix from SurfaceTexture) into the equirectangular
     * background texture: vP.y = -1 lands on the ground (texture v = 0), vP.y = +1 on the sky (v = 1),
     * matching what [SKY_F] expects from the photo panoramas.
     */
    const val VIDEO_F = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vP; out vec4 o; uniform samplerExternalOES uTex; uniform mat4 uTexM;
void main(){ vec2 uv = (uTexM*vec4(vP*0.5+0.5,0.0,1.0)).xy; o = vec4(texture(uTex,uv).rgb,1.0); }"""

    /** Scanned surfaces: dot pattern or wireframe tint via uColor. */
    const val WALL_V = """#version 300 es
in vec2 aPos; out vec2 vP; uniform mat4 uModel, uViewProj;
void main(){ vP=aPos; gl_Position=uViewProj*uModel*vec4(aPos.x,0.0,aPos.y,1.0); }"""
    const val WALL_F = """#version 300 es
precision highp float;
in vec2 vP; out vec4 o; uniform float uAlpha; uniform vec4 uColor; uniform int uWire;
void main(){
  if(uWire==1){
    o = vec4(uColor.rgb, uColor.a*uAlpha);
    return;
  }
  float r = length(fract(vP/0.12)-0.5)*0.12; float w = fwidth(r)+0.0005;
  o = vec4(uColor.rgb, (0.09+0.72*(1.0-smoothstep(0.007,0.007+w,r)))*uColor.a*uAlpha);
}"""

    /** Sparse 3D feature point cloud visualizer for spatial room debugging. */
    const val POINT_V = """#version 300 es
in vec3 aPos; uniform mat4 uViewProj; uniform float uPointSize;
void main(){ gl_Position=uViewProj*vec4(aPos,1.0); gl_PointSize=uPointSize; }"""
    const val POINT_F = """#version 300 es
precision mediump float;
out vec4 o; uniform vec4 uColor; uniform float uAlpha;
void main(){
  vec2 c = gl_PointCoord - 0.5;
  float r2 = dot(c,c);
  if(r2>0.25) discard;
  float a = smoothstep(0.25, 0.05, r2);
  o = vec4(uColor.rgb, uColor.a*uAlpha*a);
}"""

    const val QUAD_V = """#version 300 es
in vec2 aPos; out vec2 vP; out vec2 vUv; out vec3 vW;
uniform mat4 uModel, uViewProj; uniform vec2 uSize; uniform float uPad; uniform vec3 uEye;
uniform float uCurve; uniform float uCurveW;
void main(){
  vP = aPos*(uSize+2.0*uPad); vUv = vP/uSize+0.5;
  float zOff = 0.0;
  if(uCurve>0.005 && uCurveW>0.001){
    float theta = clamp(uCurve, 0.0, 1.0) * 1.04719755;
    float radius = uCurveW / theta;
    float ang = (vP.x / uCurveW) * theta;
    zOff = radius * (1.0 - cos(ang));
  }
  vec4 w = uModel*vec4(vP.x, vP.y, zOff, 1.0); vW = w.xyz-uEye; gl_Position = uViewProj*w;
}"""

    const val SOLID = 0
    const val IMAGE = 1
    const val GLASS = 2
    const val SHADOW = 3
    const val RING = 4
    /** Floating keyboard platter: frosted translucent glass, a fake soft backdrop under a cool tint from uColor. */
    const val KEYGLASS = 5
    /** Translucent keycap, pill or rounded key: top-lit, bevel, ring on hover (uHover) and flash on press (uParam). */
    const val KEYCAP = 6
    /** Keyboard top bar: dark navy, only its top corners rounded. */
    const val KEYBAR = 7

    fun quadF(external: Boolean) = """#version 300 es
${if (external) "#extension GL_OES_EGL_image_external_essl3 : require" else ""}
precision highp float;
in vec2 vP; in vec2 vUv; in vec3 vW; out vec4 o;
uniform int uMode; uniform vec2 uSize; uniform float uRadius, uAlpha, uHover, uParam, uPad, uFade;
uniform vec4 uColor; uniform vec2 uHit; uniform mat4 uTexM;
uniform ${if (external) "samplerExternalOES" else "sampler2D"} uTex;
uniform sampler2D uEnv; uniform mat4 uHeadInv; uniform int uCamera; uniform vec2 uCamTan;
$EQUIRECT
float box(vec2 p, vec2 b, float r){ vec2 q=abs(p)-b+r; return length(max(q,0.0))+min(max(q.x,q.y),0.0)-r; }
vec3 backdrop(vec3 w){
  // Blurred copy of what is behind the glass (room, environment or camera): one lookup in the small mip
  // levels of the environment texture. No extra render pass, no blur texture, no per-frame allocation.
  vec3 d = normalize(w);
  if(uCamera==1){
    // Head-locked camera picture: the direction in the head frame gives the pixel in the camera frame.
    vec3 v = mat3(uHeadInv)*d;
    vec2 uv = clamp(v.xy/max(-v.z,0.01)/uCamTan*0.5+0.5, 0.0, 1.0);
    return textureLod(uEnv, vec2(uv.x,1.0-uv.y), 5.5).rgb;
  }
  // Panorama environments and the scanned room surround (alpha = how much of the room is known).
  vec4 e = textureLod(uEnv, equirect(d), 6.0); return e.rgb/max(e.a,0.05);
}
vec4 image(vec2 uv){
  ${
        if (external) """
  // External textures have no mipmaps: 4 samples per pixel so distant text doesn't shimmer.
  vec2 dx=dFdx(uv), dy=dFdy(uv); vec4 s=vec4(0.0);
  s+=texture(uTex,(uTexM*vec4(clamp(uv+dx*0.125+dy*0.375,0.0,1.0),0.0,1.0)).xy);
  s+=texture(uTex,(uTexM*vec4(clamp(uv-dx*0.125-dy*0.375,0.0,1.0),0.0,1.0)).xy);
  s+=texture(uTex,(uTexM*vec4(clamp(uv+dx*0.375-dy*0.125,0.0,1.0),0.0,1.0)).xy);
  s+=texture(uTex,(uTexM*vec4(clamp(uv-dx*0.375+dy*0.125,0.0,1.0),0.0,1.0)).xy);
  return vec4(s.rgb*0.25,1.0);"""
        else "return texture(uTex, vec2(uv.x,1.0-uv.y), -0.6);"
    }
}
void main(){
  vec2 b = uSize*0.5; float cr = min(uRadius,min(b.x,b.y));
  float d = box(vP,b,cr);
  // Top bar: round top corners, straight bottom edge. A full rounded box with the radius clamped to the bar's
  // half height, united with a square bottom half. (A rounded box for the top half alone is shorter than twice
  // its radius, which made its distance field hit zero in the middle of the bar: a false bright line.)
  if(uMode==$KEYBAR){ d = min(box(vP,b,min(cr,b.y)), box(vP+vec2(0.0,b.y*0.5),vec2(b.x,b.y*0.5),0.0)); }
  float aa = max(fwidth(d),1e-5); float m = 1.0-smoothstep(-aa,aa*0.2,d);
  vec4 c = uColor;
  if(uMode==$SHADOW){ float s = 1.0-smoothstep(-uPad*0.5,uPad,d); o = vec4(0.0,0.0,0.0,s*s*uColor.a*uAlpha); return; }
  if(uMode==$RING){
    float r = length(vP); float w = fwidth(r); float R=b.x;
    float ring = smoothstep(R*0.72-w,R*0.72,r)*(1.0-smoothstep(R-w,R,r));
    float a = atan(vP.x,vP.y)/(2.0*PI); a = a<0.0?a+1.0:a;
    o = vec4(uColor.rgb, ring*(a<uParam?1.0:0.22)*uColor.a*uAlpha); return;
  }
  if(uMode==$KEYBAR){
    // Dark slate-blue title bar fused to the top of the platter: slightly translucent like the rest of the
    // glass keyboard, a faint trace of the blurred backdrop behind it, a hair lighter toward the top and a
    // thin soft sheen along the rim.
    vec3 g = backdrop(vW)*uFade;
    float ny = clamp(vP.y/b.y*0.5+0.5,0.0,1.0);
    vec3 fill = uColor.rgb*(0.97+0.06*ny*ny) + g*0.03;
    float w = max(fwidth(d),1e-6);
    // Edge light only: d is negative inside, so smoothstep(-t,-t*0.2,d) is 1 at the edge and 0 inside.
    float rim = smoothstep(-w*1.4,-w*0.25,d);
    fill += rim*vec3(0.62,0.72,0.95)*(0.012+0.02*ny*ny);
    c = vec4(fill, uColor.a);
  }
  if(uMode==$IMAGE){ vec4 t=image(vUv); ${if (external) "" else "if(t.a>0.001) t.rgb/=t.a;"} c = t*uColor; }
  if(uMode==$GLASS){
    // Translucent glass panel (tab dock, status pill, cards, scan panel): a blurred copy of the room,
    // environment or camera behind it, graded so white text stays readable, with light along the rim.
    vec3 g = backdrop(vW)*uFade; float l = dot(g,vec3(0.3,0.59,0.11));
    g = mix(vec3(l),g,1.25)*0.72 + 0.085;
    // Glass darkens in bright surroundings so white text stays readable.
    g /= 1.0+1.5*max(dot(g,vec3(0.3,0.59,0.11))-0.30,0.0);
    g = mix(g, uColor.rgb, uColor.a);
    // Edge light, lit from above: strongest along the top edge, softer along the bottom, faint on the sides.
    float wdt = max(0.0035, aa*1.2); float rim = smoothstep(-wdt,-wdt*0.2,d);
    float nyv = vP.y/b.y;
    g += rim*(0.085+0.30*nyv*nyv+0.09*smoothstep(0.0,1.0,nyv));
    g += 0.035*nyv;
    c = vec4(g, 0.94);
  }
  if(uMode==$KEYGLASS){
    // Keyboard platter: frosted glass. The room, environment or camera behind the keyboard is read blurred
    // (the same small mip lookup the tab dock, status pill and cards use: one lookup, no extra pass and no
    // blur texture), graded to neutral grey with its contrast softened so it only shows as gentle light and
    // dark patches, then overlayed with the slate tone t = uColor.rgb and mixed over it by uColor.a (0.78).
    // The plate is drawn with that same alpha, so the blurred room shows through the whole platter (about a
    // third of the light), a hair lighter toward the top, with a cool rim at the outer edge that is strongest
    // along the top and there is nearly opaque.
    vec3 t = uColor.rgb;
    vec3 g = backdrop(vW)*uFade;
    float gl = dot(g,vec3(0.3,0.59,0.11));
    g = mix(vec3(gl), g, 0.72);
    g = clamp(0.5+(g-0.5)*0.72, 0.0, 1.0);
    vec3 ov = mix(2.0*g*t, 1.0-2.0*(1.0-g)*(1.0-t), step(0.5,g));
    float ny = clamp(vP.y/b.y*0.5+0.5,0.0,1.0);
    float plate = clamp(uColor.a,0.0,1.0);
    g = mix(ov, t, plate);
    g *= 0.985+0.03*ny;
    float w = max(fwidth(d),1e-6);
    // Thin cool rim that hugs the outer edge only and is strongest along the top.
    float rim = smoothstep(-w*1.6,-w*0.3,d);
    g += rim*vec3(0.62,0.72,0.95)*(0.05+0.07*ny);
    c = vec4(g, clamp(plate + rim*(0.10+0.10*ny), 0.0, 0.985));
  }
  if(uMode==$KEYCAP){
    // Keycap, suggestion pill, wide special key, round mic button or the close dot: one rounded-box distance d.
    // Soft 3D look: the face uColor.rgb is lighter toward the top and shaded toward the bottom, with a broad
    // upper sheen, a lit lip along the top edge and a darker lip along the bottom edge, so the keys read as
    // gently domed rather than flat. Hovering brightens the face and draws a soft ring just inside the edge
    // (uHover, uHit). Pressing (uParam) lights a live glow: a bright core on the face, a stronger inner ring
    // and a soft halo that spills a few millimetres outside the key.
    float w = max(fwidth(d),1e-6);
    float up = clamp(vP.y/b.y*0.5+0.5,0.0,1.0);
    float top = smoothstep(0.25,1.0,up), bot = smoothstep(0.65,0.0,up);
    vec3 face = uColor.rgb*(0.87+0.23*top) + vec3(0.018*top*top);
    float a = uColor.a;
    float eL = smoothstep(-max(w*2.0,0.0020),-w*0.25,d);
    float lip = smoothstep(-max(w*7.0,0.0064),-max(w*2.4,0.0022),d)*(1.0-eL);
    face += eL*(0.075*top-0.060*bot) + lip*(0.030*top-0.040*bot);
    float hb = uHover*(0.55+0.45*uPad);
    face = mix(face,vec3(1.0),0.22*hb); a = max(a,min(a+0.14,0.96)*hb);
    float hw = max(w*3.6,0.0032);
    float ring = smoothstep(-hw,-w*0.4,d)*(1.0-smoothstep(-w*0.9,0.0,d));
    face += ring*0.50*hb; a = max(a,ring*0.55*hb);
    float pr = clamp(uParam,0.0,1.0);
    vec2 np = vP/max(b,vec2(1e-4)); float core = exp(-dot(np,np)*1.5);
    face = mix(face,vec3(1.0),0.30*pr*(0.60+0.40*core)); face += core*0.12*pr;
    a = max(a,min(a+0.26,0.985)*pr);
    float haloA = exp(-max(d,0.0)/0.0022)*0.60*pr;
    face = mix(face,vec3(0.80,0.89,1.0),clamp(haloA,0.0,1.0));
    a = max(a,haloA);
    m = max(m,(1.0-smoothstep(-aa,aa*0.2,d-0.0050*pr))*pr);
    c = vec4(face,clamp(a,0.0,1.0));
  }
  if(uHover>0.001 && uMode!=$KEYCAP){ float h = length(vP-uHit)/max(0.09, min(b.x,b.y)*1.3); c.rgb += uHover*(0.07+0.20*exp(-h*h))*max(c.a,0.0); if(uMode==$SOLID) c.a=max(c.a,uHover*0.16); }
  o = vec4(c.rgb, c.a*m*uAlpha);
}"""

    const val LENS_V = """#version 300 es
in vec2 aPos; in vec3 aUv; out vec3 vUv;
void main(){ vUv=aUv; gl_Position=vec4(aPos,0.0,1.0); }"""

    const val LENS_F = """#version 300 es
precision highp float;
in vec3 vUv; out vec4 o; uniform sampler2D uTex; uniform float uChroma; uniform int uGrid;
vec3 sampleEye(vec2 uv, float eye){
  vec2 c = clamp(uv,0.001,0.999);
  vec2 t = vec2((c.x+eye)*0.5,c.y);
  vec2 dx = dFdx(t)*0.25, dy = dFdy(t)*0.25;
  return (texture(uTex,t+dx+dy).rgb+texture(uTex,t-dx-dy).rgb+texture(uTex,t+dx-dy).rgb+texture(uTex,t-dx+dy).rgb)*0.25;
}
void main(){
  vec2 uv = clamp(vUv.xy,0.001,0.999);
  vec3 c;
  if(abs(uChroma)>0.0001){
    vec2 d = uv - 0.5;
    float r = sampleEye(0.5 + d*(1.0+uChroma), vUv.z).r;
    float g = sampleEye(uv, vUv.z).g;
    float b = sampleEye(0.5 + d*(1.0-uChroma), vUv.z).b;
    c = vec3(r, g, b);
  } else {
    c = sampleEye(uv, vUv.z);
  }
  if(uGrid==1){
    vec2 g = abs(fract(uv*10.0 - 0.5) - 0.5) / max(fwidth(uv*10.0), vec2(0.001));
    float line = 1.0 - min(min(g.x, g.y), 1.0);
    vec2 mid = abs(uv - 0.5);
    float crossHair = (mid.x<0.004 && mid.y<0.08) || (mid.y<0.004 && mid.x<0.08) ? 1.0 : 0.0;
    c = mix(c, vec3(0.25, 0.85, 1.0), line * 0.45);
    c = mix(c, vec3(1.0, 0.85, 0.25), crossHair * 0.9);
  }
  o = vec4(c, 1.0);
}"""
}
