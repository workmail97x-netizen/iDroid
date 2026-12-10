#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Host-only experiment: compare Vulkan's descriptor query with actual image requirements.
Never round guest offsets, bypass heap_place, or silently break Metal heap aliasing.
"""
from pathlib import Path
p = Path("work/src/metal2vulkan/crates/metal2vulkan-runtime/src/texture.rs")
s = p.read_text()
old = """    let requirements = needs.memory_requirements;
    (
        requirements,
        dedicated.requires_dedicated_allocation != vk::FALSE,
    )
}

/// Where a heap texture's second plane"""
new = """    let requirements = needs.memory_requirements;
    let query_dedicated = dedicated.requires_dedicated_allocation != vk::FALSE;
    if std::env::var_os("M2V_REAL_HEAP_REQUIREMENTS").is_some() {
        // Some Android drivers can report different placement requirements for the
        // descriptor-only query and an actual VkImage. Query the same image creation
        // info used by Made::make, without allocating or binding any device memory.
        if let Ok(image) = unsafe { core.device.create_image(&info, None) } {
            let mut actual_dedicated = vk::MemoryDedicatedRequirements::default();
            let mut actual = vk::MemoryRequirements2::default().push_next(&mut actual_dedicated);
            let of = vk::ImageMemoryRequirementsInfo2::default().image(image);
            unsafe {
                core.device.get_image_memory_requirements2(&of, &mut actual);
                core.device.destroy_image(image, None);
            }
            let actual = actual.memory_requirements;
            let own = actual_dedicated.requires_dedicated_allocation != vk::FALSE;
            if actual.alignment != requirements.alignment || actual.size != requirements.size
                || actual.memory_type_bits != requirements.memory_type_bits || own != query_dedicated {
                static REPORTS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
                if REPORTS.fetch_add(1, std::sync::atomic::Ordering::Relaxed) < 32 {
                    eprintln!("compat722: image requirements query size={} align={} actual size={} align={}",
                        requirements.size, requirements.alignment, actual.size, actual.alignment);
                }
            }
            return (actual, own);
        }
    }
    (requirements, query_dedicated)
}

/// Where a heap texture's second plane"""
assert s.count(old) == 1, "unexpected image requirements source"
s = s.replace(old, new)
old = """        _ => Err(Error::Refused(Refusal::HeapTexturePlace {
            offset,
            size: fit.size,
            align: fit.align,
            heap_len: heap.len,
        })),
    }
}

/// What [`make`] has made so far."""
new = """        _ => {
            static REPORTS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
            if REPORTS.fetch_add(1, std::sync::atomic::Ordering::Relaxed) < 32 {
                eprintln!("compat722: heap placement refusal base={} heap_offset={} guest_offset={} align={} size={} heap_len={} block_len={} absolute={:?}",
                    base, heap.offset, offset, fit.align, fit.size, heap.len, block_len, at);
            }
            Err(Error::Refused(Refusal::HeapTexturePlace {
                offset,
                size: fit.size,
                align: fit.align,
                heap_len: heap.len,
            }))
        }
    }
}

/// What [`make`] has made so far."""
assert s.count(old) == 1, "unexpected heap placement source"
p.write_text(s.replace(old, new))
print("Applied host-only image requirements experiment; all placement checks preserved.")
