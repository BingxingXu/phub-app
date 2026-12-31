//! Line-oriented adapter for desktop JVM service tests. Only exposes the
//! stateless service plan, using the same ABI as the Android host.
use phub_rig_runtime::{phub_task_call, phub_task_free};
use serde_json::Value;
use std::ffi::CStr;
use std::io::{self, BufRead};

fn main() {
    for line in io::stdin().lock().lines() {
        let mut input: Value = serde_json::from_str(&line.unwrap()).unwrap();
        input["cmd"] = Value::from("hostCore");
        input["op"] = Value::from("servicePlan");
        let bytes = serde_json::to_vec(&input).unwrap();
        unsafe {
            let result = phub_task_call(bytes.as_ptr(), bytes.len());
            assert!(!result.is_null());
            println!("{}", CStr::from_ptr(result).to_str().unwrap());
            phub_task_free(result);
        }
    }
}
