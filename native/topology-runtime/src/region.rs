use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};

use crate::LifecycleError;

static NEXT_REGION_OWNER_ID: AtomicU64 = AtomicU64::new(1);

/// Spatial partition dimensions, measured in chunks.
///
/// The initial default is 8 × 8 chunks. A dimension may select another positive
/// layout at creation; changing it while the dimension is active is not supported.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RegionLayout {
    width_chunks: u32,
    depth_chunks: u32,
}

impl Default for RegionLayout {
    fn default() -> Self {
        Self {
            width_chunks: 8,
            depth_chunks: 8,
        }
    }
}

impl RegionLayout {
    /// Creates a layout with positive width and depth, each representable as i32.
    pub fn new(width_chunks: u32, depth_chunks: u32) -> Result<Self, LifecycleError> {
        if width_chunks == 0
            || depth_chunks == 0
            || width_chunks > i32::MAX as u32
            || depth_chunks > i32::MAX as u32
        {
            return Err(LifecycleError::InvalidRegionLayout);
        }
        Ok(Self {
            width_chunks,
            depth_chunks,
        })
    }

    #[must_use]
    pub const fn width_chunks(self) -> u32 {
        self.width_chunks
    }

    #[must_use]
    pub const fn depth_chunks(self) -> u32 {
        self.depth_chunks
    }

    /// Maps signed chunk coordinates to a stable region coordinate.
    ///
    /// Euclidean division is intentional: negative chunks are partitioned
    /// symmetrically with non-negative chunks rather than truncating toward zero.
    #[must_use]
    pub fn region_coordinates(self, chunk_x: i32, chunk_z: i32) -> (i32, i32) {
        (
            chunk_x.div_euclid(self.width_chunks as i32),
            chunk_z.div_euclid(self.depth_chunks as i32),
        )
    }
}

/// Stable identity for a region within one dimension.
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct RegionId {
    dimension_id: String,
    x: i32,
    z: i32,
}

impl RegionId {
    #[must_use]
    pub fn dimension_id(&self) -> &str {
        &self.dimension_id
    }

    #[must_use]
    pub const fn x(&self) -> i32 {
        self.x
    }

    #[must_use]
    pub const fn z(&self) -> i32 {
        self.z
    }
}

/// Runtime identity and lifecycle for one active spatial region.
///
/// A region exists while at least one chunk in its partition is registered.
/// Its owner identifier is stable for the lifetime of this RegionContext and
/// can be used by the chunk ownership API by later scheduler integration.
pub struct RegionContext {
    id: RegionId,
    layout: RegionLayout,
    owner_id: u64,
    loaded_chunks: AtomicUsize,
    closed: AtomicBool,
}

impl RegionContext {
    pub(crate) fn new(
        dimension_id: &str,
        x: i32,
        z: i32,
        layout: RegionLayout,
    ) -> Result<Self, LifecycleError> {
        let owner_id = NEXT_REGION_OWNER_ID
            .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |current| {
                current.checked_add(1)
            })
            .map_err(|_| LifecycleError::RegionOwnerIdExhausted)?;

        Ok(Self {
            id: RegionId {
                dimension_id: dimension_id.to_owned(),
                x,
                z,
            },
            layout,
            owner_id,
            loaded_chunks: AtomicUsize::new(0),
            closed: AtomicBool::new(false),
        })
    }

    #[must_use]
    pub fn id(&self) -> &RegionId {
        &self.id
    }

    #[must_use]
    pub const fn layout(&self) -> RegionLayout {
        self.layout
    }

    /// Stable owner key for chunk leases issued while this region is active.
    #[must_use]
    pub const fn owner_id(&self) -> u64 {
        self.owner_id
    }

    #[must_use]
    pub fn loaded_chunk_count(&self) -> usize {
        self.loaded_chunks.load(Ordering::Acquire)
    }

    #[must_use]
    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Acquire)
    }

    pub(crate) fn add_chunk(&self) {
        self.loaded_chunks.fetch_add(1, Ordering::AcqRel);
    }

    pub(crate) fn remove_chunk(&self) {
        self.loaded_chunks.fetch_sub(1, Ordering::AcqRel);
    }

    pub(crate) fn close(&self) {
        self.closed.store(true, Ordering::Release);
    }
}
