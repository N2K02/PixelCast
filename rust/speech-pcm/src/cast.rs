//! Native TV-session decisions: no network, MediaSession, Android locks, or
//! identity ownership cross JNI. The caller applies each decision under the
//! original serialized cast executor/lock.
use jni_sys::{JNIEnv,jclass,jint,jlong};

const INVALID:i64=i64::MIN;
fn finished(position:i64,duration:i64)->bool{duration>0&&position>=duration-(15000.min(duration/2))}
fn poll(state:i32,flags:i32,reached:i64,duration:i64)->i32{
 if !(0..=3).contains(&state)||flags&!15!=0{return -1}
 let started=flags&1!=0;let ended=flags&2!=0;let next=flags&4!=0;let position=flags&8!=0;
 match state{
  0=>1, // play/resume
  1=>2, // pause
  2 if started&&!ended=>{
   if !finished(reached,duration){3}else if next{4}else{5}
  }
  2=>0, // already stopped/not started
  _ if position&&!ended=>6, // transitional position only
  _=>0,
 }
}
fn policy(op:i32,a:i64,b:i64,flags:i32)->i64{
 match op{
  0 if flags&!15==0=>{ // scheduled polling
   if flags&1==0{-1}else if flags&2!=0{1}else if flags&4!=0&&flags&8==0{30}else{5}
  }
  1=>{ // seek clamp
   let max=if b>0{(b-1000).max(0)}else{i64::MAX};a.clamp(0,max)
  }
  2=>(b>=300000&&a>=60000&&a<b-60000) as i64, // save position
  3=>finished(a,b) as i64,
  4 if flags&!3==0=>{ // paused rest due: a now, b restAt or -1
   if flags&1!=0{return -2} // reset
   if flags&2!=0{return -3} // already resting
   if a<0||b< -1{return INVALID}
   let due=if b==-1{a.checked_add(300000).unwrap_or(INVALID)}else{b};
   if due==INVALID{INVALID}else if a>=due{-4}else{due}
  }
  5=>{ // after Kotlin publishes resting=true, inspect latest volatile read
   if a<0||b< -1{return INVALID}
   if b>=0&&a.checked_sub(b).is_some_and(|elapsed|elapsed<10000){
    a.checked_add(60000).unwrap_or(INVALID)
   }else{-1}
  }
  6 if a>=0=>a.checked_add(60000).unwrap_or(INVALID), // wake grace
  7 if flags&!1==0=>if a>0{a}else if flags&1!=0{0}else{b}, // resume place
  8=>(a==5) as i64, // repeated failed polling threshold
  _=>INVALID,
 }
}

#[no_mangle]pub unsafe extern "system" fn Java_com_pixelcast_app_CastNative_pollNative(
 _:*mut JNIEnv,_:jclass,state:jint,flags:jint,reached:jlong,duration:jlong)->jint{
 poll(state,flags,reached,duration)
}
#[no_mangle]pub unsafe extern "system" fn Java_com_pixelcast_app_CastNative_policyNative(
 _:*mut JNIEnv,_:jclass,op:jint,a:jlong,b:jlong,flags:jint)->jlong{policy(op,a,b,flags)}

#[cfg(test)]mod tests{
 use super::*;
 #[test]fn poll_actions_preserve_stop_and_queue(){
  assert_eq!(poll(0,0,0,0),1);assert_eq!(poll(1,0,0,0),2);
  assert_eq!(poll(2,0,0,10000),0);assert_eq!(poll(2,3,10000,10000),0);
  assert_eq!(poll(2,1,1000,10000),3);assert_eq!(poll(2,5,10000,10000),4);
  assert_eq!(poll(2,1,10000,10000),5);assert_eq!(poll(3,8,0,0),6);
  assert_eq!(poll(3,10,0,0),0);assert_eq!(poll(4,0,0,0),-1);
 }
 #[test]fn rest_recovery_and_polling(){
  assert_eq!(policy(4,1000,-1,0),301000);
  assert_eq!(policy(4,301000,301000,0),-4);
  assert_eq!(policy(5,301000,300000,0),361000);
  assert_eq!(policy(5,301000,291000,0),-1);
  assert_eq!(policy(6,301000,0,0),361000);
  assert_eq!(policy(0,0,0,5),30);assert_eq!(policy(0,0,0,13),5);
  assert_eq!(policy(0,0,0,3),1);assert_eq!(policy(0,0,0,0),-1);
  assert_eq!(policy(4,i64::MAX,-1,0),INVALID);
  assert_eq!(policy(6,i64::MAX,0,0),INVALID);
 }
 #[test]fn resume_seek_boundaries(){
  assert_eq!(policy(1,99,10,0),0);
  assert_eq!(policy(1,i64::MAX,0,0),i64::MAX);
  assert_eq!(policy(2,60000,300000,0),1);
  assert_eq!(policy(2,240000,300000,0),0);
  assert_eq!(policy(3,10000,10000,0),1);
  assert_eq!(policy(7,50,100,1),50);
  assert_eq!(policy(7,0,100,1),0);
  assert_eq!(policy(8,5,0,0),1);
 }
}

// App-owned UPnP response extraction. Mirrors the existing non-greedy regex
// for ASCII XML tag names/prefixes, including differing prefixes on close.
// Kotlin retains Unicode trim/format/error semantics and all network I/O.
fn word(c:u16)->bool{matches!(c,48..=57|65..=90|95|97..=122)}
fn tag_at(xml:&[u16],at:usize,name:&[u16],closing:bool)->Option<usize>{
 if xml.get(at)!=Some(&60){return None}
 let mut start=at+1;
 if closing {
  if xml.get(start)!=Some(&47){return None}start+=1;
 }
 let mut end=start;
 while xml.get(end).is_some_and(|&c|word(c)){end+=1}
 if end==start{return None}
 if xml.get(end)==Some(&58){start=end+1;end=start;while xml.get(end).is_some_and(|&c|word(c)){end+=1}}
 if xml.get(end)!=Some(&62)||xml.get(start..end)!=Some(name){return None}
 Some(end+1)
}
fn tag(xml:&[u16],name:&[u16])->i64{
 if xml.len()>262144||name.is_empty()||name.len()>64||name.iter().any(|&c|!word(c)){return -2}
 let mut content=None;
 for (i,&ch) in xml.iter().enumerate(){
  if ch!=60{continue}
  if let Some(start)=content{
   if i>=start&&tag_at(xml,i,name,true).is_some(){return ((start as i64)<<32)|i as i64}
  }else if let Some(start)=tag_at(xml,i,name,false){content=Some(start);}
 }
 -1
}
#[no_mangle]pub unsafe extern "system" fn Java_com_pixelcast_app_CastNative_tagNative(
 env:*mut JNIEnv,_:jclass,xml:jni_sys::jstring,name:jni_sys::jstring)->jlong{
 if env.is_null()||xml.is_null()||name.is_null(){return -2}
 let t=unsafe{&(**env).v1_2};
 let n=unsafe{(t.GetStringLength)(env,xml)};let m=unsafe{(t.GetStringLength)(env,name)};
 if n<0||n>262144||m<1||m>64{return -2}
 let mut key=[0u16;64];
 unsafe{(t.GetStringRegion)(env,name,0,m,key.as_mut_ptr())};
 if unsafe{(t.ExceptionCheck)(env)}{return -2}
 let values=unsafe{(t.GetStringChars)(env,xml,core::ptr::null_mut())};
 if values.is_null(){return -2}
 // SAFETY: immutable JVM UTF16 borrowed for bounded duration and released.
 let result=tag(unsafe{core::slice::from_raw_parts(values,n as usize)},&key[..m as usize]);
 unsafe{(t.ReleaseStringChars)(env,xml,values)};
 result
}
#[cfg(test)]mod tag_tests{
 use super::*;
 fn t(x:&str,k:&str)->i64{tag(&x.encode_utf16().collect::<Vec<_>>(),&k.encode_utf16().collect::<Vec<_>>())}
 #[test]fn prefixes_and_first_non_greedy_value(){
  assert_eq!(t("<p:X> one </q:X><X>two</X>","X"),(5i64<<32)|10);
  assert_eq!(t("<X></X>","X"),(3i64<<32)|3);
  assert_eq!(t("<X a='1'>no</X>","X"),-1);
  assert_eq!(t("<X>not closed","X"),-1);
  assert_eq!(t("<X>one</X>","X.*"),-2);
 }
}
