//! General-rate streaming PCM converter. Same monotonic f64 phase and weighted
//! averaging/interpolation as the Kotlin fallback; primitive batches only.
use core::{ptr,slice};
use jni_sys::{JNIEnv,jboolean,jclass,jobject,jdouble,jfloatArray,jint,jlongArray,jshortArray,JNI_ABORT};

const MAX_INPUT:usize=262_144;
const MAX_CHANNELS:usize=8;
const MAX_CARRY:usize=16;
const MAX_OUTPUT:usize=524_320;

fn validate(input:usize,channels:usize,rate:i32,carry:usize,phase:f64,capacity:usize)->Option<(usize,f64)>{
    if input>MAX_INPUT || !(1..=MAX_CHANNELS).contains(&channels) || input%channels!=0 ||
        !(8_000..=192_000).contains(&rate) || carry>MAX_CARRY || !(0.0..1.0).contains(&phase) {return None}
    let step=rate as f64/16_000.0;
    let total=carry+input/channels;
    let wanted=(total as f64/step) as usize+1;
    if capacity!=wanted || capacity>MAX_OUTPUT {return None}
    Some((total,step))
}

#[inline(always)]
fn sample(input:impl Fn(usize)->i16,channels:usize,carry:&[f32],i:usize)->f32{
    if i<carry.len(){return carry[i]}
    let at=(i-carry.len())*channels;
    if channels==1{return input(at) as f32}
    if channels==2{return (input(at) as f32+input(at+1) as f32)/2.0}
    let mut sum=0.0_f32;
    for i in at..at+channels{sum+=input(i) as f32}
    sum/channels as f32
}

// Round mathematical ties toward +infinity without adding .5 first, which
// can round an immediately-below-half floating point number onto the tie.
fn rounded(x:f64)->i16{
    let trunc=x as i32;
    let lower=if trunc as f64>x{trunc-1}else{trunc};
    let round=if x-lower as f64>=0.5{lower+1}else{lower};
    round.clamp(i16::MIN as i32,i16::MAX as i32) as i16
}

fn convert(input:&[i16],channels:usize,rate:i32,carry:&[f32],phase:f64,
           out:&mut [i16],next:&mut [f32])->Option<(usize,usize,f64)>{
    convert_samples(input.len(), |i| input[i], channels, rate, carry, phase, out, next)
}

fn convert_samples(count:usize,input:impl Fn(usize)->i16,channels:usize,rate:i32,carry:&[f32],phase:f64,
                   out:&mut [i16],next:&mut [f32])->Option<(usize,usize,f64)>{
    let (total,step)=validate(count,channels,rate,carry.len(),phase,out.len())?;
    if next.len()!=MAX_CARRY || carry.iter().any(|v|!(-32768.0..=32767.0).contains(v)){return None}
    // Mono PCM already at the target rate needs no averaging or rounding
    // of new i16 samples. Keep the existing one-frame lookahead and round
    // any fractional carry left by a previous conversion exactly as before.
    if phase==0.0 && rate==16000 && channels==1 {
        let n=total.saturating_sub(1);
        let rem=total-n;
        let from_carry=n.min(carry.len());
        for (dst,&value) in out[..from_carry].iter_mut().zip(carry) {
            *dst=super::round_java(value as f64);
        }
        for (i,dst) in out[from_carry..n].iter_mut().enumerate() {
            *dst=input(i);
        }
        if rem!=0 {next[0]=sample(&input,channels,carry,n);}
        return Some((n,rem,0.0));
    }
    // Integer rates do not need the fractional sample cache or weighted
    // window. Preserve exact lookahead, carry and ties.
    if phase==0.0 && rate%16000==0 && (1..=6).contains(&(rate/16000)){
        let ratio=(rate/16000) as usize;
        let n=total.saturating_sub(1)/ratio;
        let rem=total-n*ratio;
        if n>out.len()||rem>next.len(){return None}
        let mut i=0;
        for value in &mut out[..n]{
            let mut sum=0.0_f64;
            for index in i..i+ratio{sum+=sample(&input,channels,carry,index) as f64}
            *value=super::round_java(sum/ratio as f64);
            i+=ratio;
        }
        for value in &mut next[..rem]{*value=sample(&input,channels,carry,i);i+=1}
        return Some((n,rem,0.0))
    }
    let mut at=phase;
    let mut n=0;
    // Decoder positions advance monotonically. Adjacent averaging windows
    // share one frame, and interpolation reuses two. Keep just those frames.
    let mut recent=[(usize::MAX,0.0_f32);2];
    let mut read=|index:usize|{
        if recent[0].0==index{return recent[0].1}
        if recent[1].0==index{return recent[1].1}
        let value=sample(&input,channels,carry,index);
        recent[0]=recent[1];recent[1]=(index,value);value
    };
    while at+step.max(1.0)+1.0<=total as f64{
        if n>=out.len(){return None}
        let from=at;let to=at+step;
        let mut i=from as usize;
        let value=if step<1.0{
            let a=read(i);
            let b=read(i+1);
            a as f64+(b-a) as f64*(from-i as f64)
        }else{
            let mut sum=0.0;
            while (i as f64)<to{
                if i>=total{return None}
                sum+=read(i) as f64*(to.min(i as f64+1.0)-from.max(i as f64));
                i+=1;
            }
            sum/(to-from)
        };
        out[n]=rounded(value);
        n+=1;
        at+=step;
    }
    let used=(at as usize).min(total);
    let remaining=total-used;
    if remaining>next.len(){return None}
    for (i,x) in next[..remaining].iter_mut().enumerate(){*x=sample(&input,channels,carry,used+i)}
    Some((n,remaining,at-used as f64))
}

// SAFETY: only validated JVM-owned primitive arrays; forbid input/output
// aliasing, bound every shape, keep no references and release all JNI elements.
// The metadata is published only after successful conversion.
unsafe fn fractional_jni(env:*mut JNIEnv,input:jshortArray,count:jint,channels:jint,rate:jint,
                         phase:jdouble,carry:jfloatArray,output:jshortArray,next:jfloatArray,meta:jlongArray)->jboolean{
    if env.is_null()||input.is_null()||carry.is_null()||output.is_null()||next.is_null()||meta.is_null()||
        count<0||channels<=0{return false}
    let table=unsafe{&(**env).v1_2};
    if unsafe{(table.IsSameObject)(env,input,output)}||unsafe{(table.IsSameObject)(env,carry,next)}{return false}
    let n=unsafe{(table.GetArrayLength)(env,input)};
    let c=unsafe{(table.GetArrayLength)(env,carry)};
    let o=unsafe{(table.GetArrayLength)(env,output)};
    let m=unsafe{(table.GetArrayLength)(env,next)};
    let k=unsafe{(table.GetArrayLength)(env,meta)};
    if unsafe{(table.ExceptionCheck)(env)}||n<0||n as usize>MAX_INPUT||count>n||c<0||o<0||
        m!=MAX_CARRY as jint||k!=3||validate(count as usize,channels as usize,rate,c as usize,phase,o as usize).is_none(){return false}
    let mut old=[0.0_f32;MAX_CARRY];let mut new=[0.0_f32;MAX_CARRY];
    if c>0{
        unsafe{(table.GetFloatArrayRegion)(env,carry,0,c,old.as_mut_ptr())};
        if unsafe{(table.ExceptionCheck)(env)}{return false}
    }
    if old[..c as usize].iter().any(|v|!(-32768.0..=32767.0).contains(v)){return false}
    let src=if count==0{ptr::null_mut()}else{unsafe{(table.GetShortArrayElements)(env,input,ptr::null_mut())}};
    if count>0&&src.is_null(){return false}
    let dst=unsafe{(table.GetShortArrayElements)(env,output,ptr::null_mut())};
    if dst.is_null(){if !src.is_null(){unsafe{(table.ReleaseShortArrayElements)(env,input,src,JNI_ABORT)}}return false}
    let result={
        let values=if count==0{&[]}else{unsafe{slice::from_raw_parts(src,count as usize)}};
        let out=unsafe{slice::from_raw_parts_mut(dst,o as usize)};
        convert(values,channels as usize,rate,&old[..c as usize],phase,out,&mut new)
    };
    unsafe{(table.ReleaseShortArrayElements)(env,output,dst,if result.is_some(){0}else{JNI_ABORT})};
    if !src.is_null(){unsafe{(table.ReleaseShortArrayElements)(env,input,src,JNI_ABORT)}}
    let Some((n,rem,pos))=result else{return false};
    if unsafe{(table.ExceptionCheck)(env)}{return false}
    if rem>0{unsafe{(table.SetFloatArrayRegion)(env,next,0,rem as jint,new.as_ptr())}}
    if unsafe{(table.ExceptionCheck)(env)}{return false}
    let state=[n as i64,rem as i64,pos.to_bits() as i64];
    unsafe{(table.SetLongArrayRegion)(env,meta,0,3,state.as_ptr())};
    !unsafe{(table.ExceptionCheck)(env)}
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_movietogether_app_watch_SpeechPcm_fractionalNative(
 env:*mut JNIEnv,_:jclass,input:jshortArray,count:jint,channels:jint,rate:jint,
 phase:jdouble,carry:jfloatArray,output:jshortArray,next:jfloatArray,meta:jlongArray)->jboolean{
 unsafe{fractional_jni(env,input,count,channels,rate,phase,carry,output,next,meta)}
}
#[no_mangle]
pub unsafe extern "system" fn Java_com_pixelcast_app_SpeechPcm_fractionalNative(
 env:*mut JNIEnv,_:jclass,input:jshortArray,count:jint,channels:jint,rate:jint,
 phase:jdouble,carry:jfloatArray,output:jshortArray,next:jfloatArray,meta:jlongArray)->jboolean{
 unsafe{fractional_jni(env,input,count,channels,rate,phase,carry,output,next,meta)}
}

// Direct PCM input is borrowed only while the synchronous decoder call owns
// its buffer. Native byte order is explicit; unaligned positions are safe.
fn convert_bytes(bytes:&[u8],float:bool,channels:usize,rate:i32,carry:&[f32],phase:f64,
                 out:&mut [i16],next:&mut [f32])->Option<(usize,usize,f64)>{
    let width=if float{4}else{2};
    if bytes.len()%width!=0{return None}
    let count=bytes.len()/width;
    if float && bytes.as_ptr().align_offset(core::mem::align_of::<f32>())==0 {
        // SAFETY: exact length, checked alignment, all f32 bit patterns valid.
        let samples=unsafe{slice::from_raw_parts(bytes.as_ptr().cast::<f32>(),count)};
        convert_samples(count, |i| (samples[i]*32767.0).clamp(-32768.0,32767.0) as i16,
            channels,rate,carry,phase,out,next)
    } else if float {
        convert_samples(count, |i| {
            let at=i*4;
            // Kotlin Float.toInt() maps NaN to zero and clamps infinities
            // after multiplying in f32. Rust's saturating cast matches that.
            (f32::from_ne_bytes([bytes[at],bytes[at+1],bytes[at+2],bytes[at+3]])*32767.0)
                .clamp(-32768.0,32767.0) as i16
        },channels,rate,carry,phase,out,next)
    } else if bytes.as_ptr().align_offset(core::mem::align_of::<i16>())==0 {
        // SAFETY: length divisible by 2, pointer alignment checked, immutable
        // native-endian codec bytes, any bit pattern is a valid signed i16.
        let samples=unsafe{slice::from_raw_parts(bytes.as_ptr().cast::<i16>(),count)};
        convert(samples,channels,rate,carry,phase,out,next)
    } else {
        convert_samples(count, |i| {let at=i*2;i16::from_ne_bytes([bytes[at],bytes[at+1]])},
            channels,rate,carry,phase,out,next)
    }
}

// SAFETY: only the codec-owned immutable byte region, validated offset and
// size, JVM-owned output arrays. No native pointer retained past this call.
unsafe fn direct_jni(env:*mut JNIEnv,input:jobject,offset:jint,bytes:jint,float:jboolean,
                     channels:jint,rate:jint,phase:jdouble,carry:jfloatArray,
                     output:jshortArray,next:jfloatArray,meta:jlongArray)->jboolean{
    if env.is_null()||input.is_null()||carry.is_null()||output.is_null()||next.is_null()||
        meta.is_null()||offset<0||bytes<0||channels<=0{return false}
    let width=if float{4}else{2};
    if bytes as usize>MAX_INPUT*width||bytes as usize%width!=0{return false}
    let table=unsafe{&(**env).v1_4};
    let cap=unsafe{(table.GetDirectBufferCapacity)(env,input)};
    let addr=unsafe{(table.GetDirectBufferAddress)(env,input)};
    if addr.is_null()||cap<0||i64::from(offset)+i64::from(bytes)>cap{return false}
    let table=unsafe{&(**env).v1_2};
    if unsafe{(table.IsSameObject)(env,carry,next)}{return false}
    let c=unsafe{(table.GetArrayLength)(env,carry)};
    let o=unsafe{(table.GetArrayLength)(env,output)};
    let m=unsafe{(table.GetArrayLength)(env,next)};
    let k=unsafe{(table.GetArrayLength)(env,meta)};
    let count=bytes as usize/width;
    if unsafe{(table.ExceptionCheck)(env)}||c<0||o<0||m!=MAX_CARRY as jint||k!=3||
        validate(count,channels as usize,rate,c as usize,phase,o as usize).is_none(){return false}
    let mut old=[0.0_f32;MAX_CARRY];let mut new=[0.0_f32;MAX_CARRY];
    if c>0{unsafe{(table.GetFloatArrayRegion)(env,carry,0,c,old.as_mut_ptr())};
        if unsafe{(table.ExceptionCheck)(env)}{return false}}
    if old[..c as usize].iter().any(|v|!(-32768.0..=32767.0).contains(v)){return false}
    let dst=unsafe{(table.GetShortArrayElements)(env,output,ptr::null_mut())};
    if dst.is_null(){return false}
    let result={
        let values=unsafe{slice::from_raw_parts((addr as *const u8).add(offset as usize),bytes as usize)};
        let out=unsafe{slice::from_raw_parts_mut(dst,o as usize)};
        convert_bytes(values,float,channels as usize,rate,&old[..c as usize],phase,out,&mut new)
    };
    unsafe{(table.ReleaseShortArrayElements)(env,output,dst,if result.is_some(){0}else{JNI_ABORT})};
    let Some((n,rem,pos))=result else{return false};
    if unsafe{(table.ExceptionCheck)(env)}{return false}
    if rem>0{unsafe{(table.SetFloatArrayRegion)(env,next,0,rem as jint,new.as_ptr())}}
    if unsafe{(table.ExceptionCheck)(env)}{return false}
    let state=[n as i64,rem as i64,pos.to_bits() as i64];
    unsafe{(table.SetLongArrayRegion)(env,meta,0,3,state.as_ptr())};
    !unsafe{(table.ExceptionCheck)(env)}
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_movietogether_app_watch_SpeechPcm_directNative(
 env:*mut JNIEnv,_:jclass,input:jobject,offset:jint,bytes:jint,float:jboolean,channels:jint,rate:jint,
 phase:jdouble,carry:jfloatArray,output:jshortArray,next:jfloatArray,meta:jlongArray)->jboolean{
 unsafe{direct_jni(env,input,offset,bytes,float,channels,rate,phase,carry,output,next,meta)}
}
#[no_mangle]
pub unsafe extern "system" fn Java_com_pixelcast_app_SpeechPcm_directNative(
 env:*mut JNIEnv,_:jclass,input:jobject,offset:jint,bytes:jint,float:jboolean,channels:jint,rate:jint,
 phase:jdouble,carry:jfloatArray,output:jshortArray,next:jfloatArray,meta:jlongArray)->jboolean{
 unsafe{direct_jni(env,input,offset,bytes,float,channels,rate,phase,carry,output,next,meta)}
}

#[cfg(test)]
mod direct_tests {
 use super::*;
 #[test]fn exact_float_and_short_bytes(){
  let input=[f32::NAN, f32::INFINITY, f32::NEG_INFINITY, -0.5, 0.5, 0., 1., -1.];
  let bytes:Vec<u8>=input.iter().flat_map(|x|x.to_ne_bytes()).collect();
  let pcm:Vec<i16>=input.iter().map(|x|(x*32767.).clamp(-32768.,32767.) as i16).collect();
  let short:Vec<u8>=pcm.iter().flat_map(|x|x.to_ne_bytes()).collect();
  for (rate,capacity) in [(8000,17),(16000,9),(24000,6),(48000,3)]{
   let (mut a,mut b,mut c)=(vec![0;capacity],vec![0;capacity],vec![0;capacity]);
   let (mut an,mut bn,mut cn)=([0.;16],[0.;16],[0.;16]);
   let expected=convert(&pcm,1,rate,&[],0.,&mut a,&mut an);
   assert!(expected.is_some());
   assert_eq!(expected,convert_bytes(&bytes,true,1,rate,&[],0.,&mut b,&mut bn));
   assert_eq!(expected,convert_bytes(&short,false,1,rate,&[],0.,&mut c,&mut cn));
   assert_eq!(a,b);assert_eq!(a,c);assert_eq!(an,bn);assert_eq!(an,cn);
  }
 }
 #[test]fn malformed_byte_count_and_frames_reject(){
  let mut out=[99;4];let mut next=[12.;16];
  assert!(convert_bytes(&[1,2,3],false,1,16000,&[],0.,&mut out,&mut next).is_none());
  assert!(convert_bytes(&[1,2,3,4],true,2,16000,&[],0.,&mut out,&mut next).is_none());
  assert_eq!(out,[99;4]);assert_eq!(next,[12.;16]);
 }
}

#[cfg(test)]
mod tests{
 use super::*;
 #[test]fn target_rate_mono_preserves_lookahead_and_fractional_carry(){
  let carry_values=[-32768.,-1.5,-0.5,0.5,1.5,32767.,0.,2.,3.,4.,5.,6.,7.,8.,9.,10.];
  let mut seed=37u32;
  for len in [0,1,2,17,257,MAX_INPUT] {
   let pcm:Vec<i16>=(0..len).map(|_|{seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);(seed>>16) as i16}).collect();
   for carry_len in [0,1,2,MAX_CARRY] {
    let carry=&carry_values[..carry_len];
    let total=len+carry_len;let n=total.saturating_sub(1);
    let mut out=vec![123;total+1];let mut next=[42.;MAX_CARRY];
    let expected:Vec<i16>=(0..n).map(|i|super::super::round_java(sample(|j|pcm[j],1,carry,i) as f64)).collect();
    assert_eq!(convert(&pcm,1,16000,carry,0.,&mut out,&mut next),Some((n,total-n,0.)));
    assert_eq!(&out[..n],&expected[..]);
    assert!(out[n..].iter().all(|&v|v==123));
    if total>0{assert_eq!(next[0],sample(|j|pcm[j],1,carry,n));}
    else{assert_eq!(next[0],42.);}
    assert!(next[1..].iter().all(|&v|v==42.));
   }
  }
 }
 #[test]fn interpolate_preserves_fractional_phase_and_carry(){
  let mut out=[0;9];let mut carry=[0.;16];
  let r=convert(&[0,100,200,300],1,8000,&[],0.,&mut out,&mut carry).unwrap();
  assert_eq!(r,(5,2,0.5));assert_eq!(&out[..5],&[0,50,100,150,200]);assert_eq!(&carry[..2],&[200.,300.]);
 }
 #[test]fn downsampling_and_rounding_boundaries(){
  let mut out=[0;4];let mut carry=[0.;16];
  let r=convert(&[0,100,200,300,400,500],1,24000,&[],0.,&mut out[..5.min(4)],&mut carry);
  assert!(r.is_none()); // capacity must be exact
  let mut out=[0;5];
  let r=convert(&[0,100,200,300,400,500],1,24000,&[],0.,&mut out,&mut carry).unwrap();
  assert_eq!(r,(3,2,0.5));assert_eq!(&out[..3],&[33,167,333]);
  assert_eq!(rounded(f64::from_bits(0.5f64.to_bits()-1)),0);
  assert_eq!(rounded(-1.5),-1);assert_eq!(rounded(0.5),1);
 }
 #[test]fn malformed_state_is_rejected(){
  let mut out=[99];let mut next=[17.;16];
  assert!(convert(&[],1,44100,&[],f64::NAN,&mut out,&mut next).is_none());
  assert!(convert(&[],0,44100,&[],0.,&mut out,&mut next).is_none());
  assert!(convert(&[],1,7999,&[],0.,&mut out,&mut next).is_none());
  assert!(convert(&[],1,44100,&[f32::NAN],0.,&mut out,&mut next).is_none());
  assert_eq!(out,[99]);
 }
}
