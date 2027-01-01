//! General-rate streaming PCM converter. Same monotonic f64 phase and weighted
//! averaging/interpolation as the Kotlin fallback; primitive batches only.
use core::{ptr,slice};
use jni_sys::{JNIEnv,jboolean,jclass,jdouble,jfloatArray,jint,jlongArray,jshortArray,JNI_ABORT};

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
fn sample(input:&[i16],channels:usize,carry:&[f32],i:usize)->f32{
    if i<carry.len(){return carry[i]}
    let at=(i-carry.len())*channels;
    if channels==1{return input[at] as f32}
    if channels==2{return (input[at] as f32+input[at+1] as f32)/2.0}
    let mut sum=0.0_f32;
    for &x in &input[at..at+channels]{sum+=x as f32}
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
    let (total,step)=validate(input.len(),channels,rate,carry.len(),phase,out.len())?;
    if next.len()!=MAX_CARRY || carry.iter().any(|v|!(-32768.0..=32767.0).contains(v)){return None}
    let mut at=phase;
    let mut n=0;
    // Decoder positions advance monotonically. Adjacent averaging windows
    // share one frame, and interpolation reuses two. Keep just those frames.
    let mut recent=[(usize::MAX,0.0_f32);2];
    let mut read=|index:usize|{
        if recent[0].0==index{return recent[0].1}
        if recent[1].0==index{return recent[1].1}
        let value=sample(input,channels,carry,index);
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
    for (i,x) in next[..remaining].iter_mut().enumerate(){*x=sample(input,channels,carry,used+i)}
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

#[cfg(test)]
mod tests{
 use super::*;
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
