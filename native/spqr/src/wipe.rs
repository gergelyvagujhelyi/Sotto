//! Wipes memory as it's freed. Signal's library doesn't wipe its keys and states itself; with this
//! every heap copy it makes is gone once dropped. What it had on the stack isn't covered.

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{compiler_fence, Ordering};

pub struct Wiping;

// SAFETY: hands everything to the system's allocator; `realloc` is the trait's own (allocate, copy,
// free), so what a growing buffer leaves behind is wiped too.
unsafe impl GlobalAlloc for Wiping {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        System.alloc(layout)
    }

    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        System.alloc_zeroed(layout)
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        wipe(ptr, layout.size());
        System.dealloc(ptr, layout)
    }
}

/// Volatile, so that the compiler can't drop writes to memory nobody reads again.
///
/// # Safety
/// `ptr` must be valid for writes of `len` bytes.
pub(crate) unsafe fn wipe(ptr: *mut u8, len: usize) {
    let words = if ptr as usize % 8 == 0 { len / 8 } else { 0 };
    for i in 0..words {
        (ptr as *mut u64).add(i).write_volatile(0);
    }
    for i in words * 8..len {
        ptr.add(i).write_volatile(0);
    }
    compiler_fence(Ordering::SeqCst);
}
