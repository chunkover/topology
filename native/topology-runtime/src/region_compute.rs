//! Bounded immutable snapshots and deterministic compute for loaded regions.
//!
//! Region snapshots contain only detached chunk data. They validate spatial
//! membership before any worker is scheduled and never retain Minecraft state.

use rayon::prelude::*;

use crate::{ChunkColumnSummary, ChunkSnapshot, RegionLayout, summarize_chunk_columns};

/// Maximum number of chunks admitted to one region snapshot.
pub const MAX_REGION_SNAPSHOT_CHUNKS: usize = 256;

/// Maximum aggregate block-state cells retained by one region snapshot.
pub const MAX_REGION_SNAPSHOT_CELLS: usize = 4_194_304;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RegionSnapshotError {
    Empty,
    TooManyChunks,
    TooManyCells,
    InconsistentChunkShape,
    OutsideRegion { chunk_x: i32, chunk_z: i32 },
    DuplicateChunk { chunk_x: i32, chunk_z: i32 },
}

impl std::fmt::Display for RegionSnapshotError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Empty => formatter.write_str("region snapshot must contain at least one chunk"),
            Self::TooManyChunks => write!(
                formatter,
                "region snapshot exceeds {MAX_REGION_SNAPSHOT_CHUNKS} chunks"
            ),
            Self::TooManyCells => write!(
                formatter,
                "region snapshot exceeds {MAX_REGION_SNAPSHOT_CELLS} block-state cells"
            ),
            Self::InconsistentChunkShape => formatter.write_str(\n                "all chunks in a region snapshot must have identical dimensions and Y range",\n            ),
            Self::OutsideRegion { chunk_x, chunk_z } => write!(
                formatter,
                "chunk ({chunk_x}, {chunk_z}) does not belong to the requested region"
            ),
            Self::DuplicateChunk { chunk_x, chunk_z } => write!(
                formatter,
                "region snapshot contains duplicate chunk ({chunk_x}, {chunk_z})"
            ),
        }
    }
}

impl std::error::Error for RegionSnapshotError {}

/// One detached chunk and its signed chunk coordinates.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RegionChunkSnapshot {
    pub chunk_x: i32,
    pub chunk_z: i32,
    pub snapshot: ChunkSnapshot,
}

/// Immutable, bounded collection of chunks belonging to one region.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RegionSnapshot {
    region_x: i32,
    region_z: i32,
    layout: RegionLayout,
    chunks: Vec<RegionChunkSnapshot>,
}

impl RegionSnapshot {
    pub fn new(
        region_x: i32,
        region_z: i32,
        layout: RegionLayout,
        mut chunks: Vec<RegionChunkSnapshot>,
    ) -> Result<Self, RegionSnapshotError> {
        if chunks.is_empty() {
            return Err(RegionSnapshotError::Empty);
        }
        if chunks.len() > MAX_REGION_SNAPSHOT_CHUNKS {
            return Err(RegionSnapshotError::TooManyChunks);
        }

        let first_shape = (
            chunks[0].snapshot.width(),
            chunks[0].snapshot.depth(),
            chunks[0].snapshot.min_y(),
            chunks[0].snapshot.height(),
        );
        let mut total_cells = 0_usize;
        for chunk in &chunks {
            let shape = (
                chunk.snapshot.width(),
                chunk.snapshot.depth(),
                chunk.snapshot.min_y(),
                chunk.snapshot.height(),
            );
            if shape != first_shape {
                return Err(RegionSnapshotError::InconsistentChunkShape);
            }
            if layout.region_coordinates(chunk.chunk_x, chunk.chunk_z) != (region_x, region_z) {
                return Err(RegionSnapshotError::OutsideRegion {
                    chunk_x: chunk.chunk_x,
                    chunk_z: chunk.chunk_z,
                });
            }
            total_cells = total_cells
                .checked_add(
                    usize::from(chunk.snapshot.width())
                        * usize::from(chunk.snapshot.depth())
                        * usize::from(chunk.snapshot.height()),
                )
                .filter(|cells| *cells <= MAX_REGION_SNAPSHOT_CELLS)
                .ok_or(RegionSnapshotError::TooManyCells)?;
        }

        chunks.sort_unstable_by_key(|chunk| (chunk.chunk_z, chunk.chunk_x));
        for pair in chunks.windows(2) {
            if pair[0].chunk_x == pair[1].chunk_x && pair[0].chunk_z == pair[1].chunk_z {
                return Err(RegionSnapshotError::DuplicateChunk {
                    chunk_x: pair[0].chunk_x,
                    chunk_z: pair[0].chunk_z,
                });
            }
        }

        Ok(Self {\n            region_x,\n            region_z,\n            layout,\n            chunks,\n        })
    }

    #[must_use]
    pub const fn region_coordinates(&self) -> (i32, i32) {
        (self.region_x, self.region_z)
    }

    #[must_use]
    pub const fn layout(&self) -> RegionLayout {
        self.layout
    }

    #[must_use]
    pub fn chunks(&self) -> &[RegionChunkSnapshot] {
        &self.chunks
    }
}

/// Summary for one chunk within a region, with deterministic local column order.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RegionChunkSummary {
    pub chunk_x: i32,
    pub chunk_z: i32,
    pub columns: Vec<ChunkColumnSummary>,
}

/// Computes all chunk summaries in parallel, returning stable Z/X chunk order.
///
/// The input is already detached and validated. Each chunk is independent here;
/// cross-chunk algorithms can build on this boundary without touching live world
/// objects or assuming that neighboring chunks are necessarily loaded.
#[must_use]
pub fn summarize_region(snapshot: &RegionSnapshot) -> Vec<RegionChunkSummary> {
    snapshot
        .chunks
        .par_iter()
        .map(|chunk| RegionChunkSummary {
            chunk_x: chunk.chunk_x,
            chunk_z: chunk.chunk_z,
            columns: summarize_chunk_columns(&chunk.snapshot),
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn chunk(x: i32, z: i32, ids: Vec<u32>) -> RegionChunkSnapshot {
        RegionChunkSnapshot {
            chunk_x: x,
            chunk_z: z,
            snapshot: ChunkSnapshot::new(2, 2, -4, 2, ids).unwrap(),
        }
    }

    #[test]
    fn sorts_chunks_and_summarizes_them_in_parallel_deterministically() {
        let layout = RegionLayout::new(2, 2).unwrap();
        let region = RegionSnapshot::new(
            -1,
            0,
            layout,
            vec![
                chunk(-1, 1, vec![0, 0, 0, 9, 0, 0, 0, 0]),
                chunk(-2, 0, vec![1, 0, 0, 0, 0, 0, 0, 0]),
                chunk(-1, 0, vec![0, 2, 0, 0, 0, 0, 0, 0]),
            ],
        )
        .unwrap();

        let first = summarize_region(&region);
        let second = summarize_region(&region);
        assert_eq!(
            first\n                .iter()\n                .map(|item| (item.chunk_x, item.chunk_z))\n                .collect::<Vec<_>>(),
            vec![(-2, 0), (-1, 0), (-1, 1)]
        );
        assert_eq!(first, second);
        assert_eq!(first[0].columns[0].non_air_blocks, 1);
        assert_eq!(first[1].columns[1].non_air_blocks, 1);
        assert_eq!(first[2].columns[3].non_air_blocks, 1);
    }

    #[test]
    fn rejects_chunks_outside_region_and_duplicates() {
        let layout = RegionLayout::new(2, 2).unwrap();
        assert!(matches!(
            RegionSnapshot::new(0, 0, layout, vec![chunk(2, 0, vec![0; 8])]),
            Err(RegionSnapshotError::OutsideRegion { .. })
        ));
        assert!(matches!(
            RegionSnapshot::new(
                0,\n                0,\n                layout,
                vec![chunk(0, 0, vec![0; 8]), chunk(0, 0, vec![1; 8])]
            ),
            Err(RegionSnapshotError::DuplicateChunk { .. })
        ));
    }

    #[test]
    fn rejects_inconsistent_chunk_dimensions_and_vertical_ranges() {
        let layout = RegionLayout::new(2, 2).unwrap();
        let mismatched = RegionChunkSnapshot {
            chunk_x: 1,
            chunk_z: 0,
            snapshot: ChunkSnapshot::new(2, 2, -3, 2, vec![0; 8]).unwrap(),
        };
        assert!(matches!(
            RegionSnapshot::new(0, 0, layout, vec![chunk(0, 0, vec![0; 8]), mismatched]),
            Err(RegionSnapshotError::InconsistentChunkShape)
        ));
    }

    #[test]
    fn negative_coordinates_use_euclidean_region_membership() {
        let layout = RegionLayout::new(8, 8).unwrap();
        let region = RegionSnapshot::new(
            -1,\n            -1,\n            layout,\n            vec![chunk(-8, -8, vec![0; 8]), chunk(-1, -1, vec![0; 8])],\n        )\n        .unwrap();
        assert_eq!(region.chunks().len(), 2);
        assert!(matches!(
            RegionSnapshot::new(-1, -1, layout, vec![chunk(0, -1, vec![0; 8])]),
            Err(RegionSnapshotError::OutsideRegion { .. })
        ));
    }

    #[test]
    fn enforces_aggregate_cell_budget() {
        let layout = RegionLayout::new(16, 16).unwrap();
        let one = ChunkSnapshot::new(16, 16, 0, 256, vec![0; 16 * 16 * 256]).unwrap();
        let chunks = (0..2)\n            .map(|index| RegionChunkSnapshot {\n                chunk_x: index,\n                chunk_z: 0,\n                snapshot: one.clone(),\n            })\n            .collect();
        assert!(matches!(
            RegionSnapshot::new(0, 0, layout, chunks),
            Err(RegionSnapshotError::TooManyCells)
        ));
    }
}
