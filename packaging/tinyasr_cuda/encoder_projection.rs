// SPDX-License-Identifier: GPL-3.0-or-later
//! Optional accelerator for large full-context encoder projections.
#![allow(unsafe_code)] // Only this module crosses the callback ABI.

use core::ffi::c_int;

type Projection = unsafe extern "C" fn(
    key: usize, input: *const f32, weights: *const f32, output: *mut f32,
    rows: u32, columns: u32, width: u32,
) -> c_int;

std::thread_local! {
    static PROJECTION: std::cell::Cell<Option<Projection>> = const { std::cell::Cell::new(None) };
    static MINIMUM_TERMS: std::cell::Cell<usize> = const { std::cell::Cell::new(0) };
    static ENCODING: std::cell::Cell<bool> = const { std::cell::Cell::new(false) };
}

#[unsafe(no_mangle)]
pub extern "C" fn avanevis_set_projection(callback: Option<Projection>, minimum_terms: usize) {
    PROJECTION.set(callback);
    MINIMUM_TERMS.set(minimum_terms);
}

pub fn encoder<T>(encode: impl FnOnce() -> T) -> T {
    let active = PROJECTION.get().is_some();
    ENCODING.set(active);
    let result = encode();
    ENCODING.set(false);
    result
}

pub fn project(
    key: usize, input: &[f32], rows: usize, columns: usize, width: usize,
    weights: impl FnOnce() -> Vec<f32>, bias: Option<&[f32]>,
) -> Option<Vec<f32>> {
    if !ENCODING.get() || rows < 16 || rows * columns * width < MINIMUM_TERMS.get() {
        return None;
    }
    let callback = PROJECTION.get()?;
    let mut output = vec![0.0; rows * columns];
    let launch = |weights, output: &mut Vec<f32>| unsafe {
        callback(key, input.as_ptr(), weights, output.as_mut_ptr(),
                 rows as u32, columns as u32, width as u32)
    };
    let mut status = launch(core::ptr::null(), &mut output);
    if status == 2 {
        status = launch(weights().as_ptr(), &mut output);
    }
    if status != 1 {
        return None;
    }
    if let Some(bias) = bias {
        for row in output.chunks_exact_mut(columns) {
            for (value, offset) in row.iter_mut().zip(bias) {
                *value += offset;
            }
        }
    }
    Some(output)
}
