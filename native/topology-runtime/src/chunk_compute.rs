//! Immutable, bounded chunk snapshots and the first native CPU compute kernel.
//!
//! This module deliberately accepts copied block-state IDs only. It never
//! accesses Minecraft objects and cannot publish results into a live world.
//! The Fabric/JVM snapshot adapter and validated commit path are separate work.

use rayon::prelude::*;
use std::error::Error;
use std::fmt::{Display, Formatter};

/// Maximum number of cells accepted in one snapshot (16 * 16 * 512).
pub const MAX_SNAPSHOT_CELLS: usize = 131_072;

/// Immutable block-state snapshot in Y-major, then Z, then X order.
/// State ID zero is treated as air by the initial summary kernel.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChunkSnapshot {
    width: u16,
    depth: u16,
    min_y: i32,
    height: u16,
    block_state_ids: Vec<u32>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ChunkSnapshotError {
    ZeroDimension,
    TooManyCells,
    YRangeOverflow,
    IncorrectBlockCount { expected: usize, actual: usize },
}

impl Display for ChunkSnapshotError {
    fn fmt(&self, f: &mut Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::ZeroDimension => f.write_str("snapshot dimensions must be non-zero"),
            Self::TooManyCells => write!(f, "snapshot exceeds {MAX_SNAPSHOT_CELLS} cells"),
            Self::YRangeOverflow => {
                f.write_str("snapshot Y range exceeds signed 32-bit coordinates")
            }
            Self::IncorrectBlockCount { expected, actual } => {
                write!(f, "snapshot requires {expected} block IDs, got {actual}")
            }
        }
    }
}

impl Error for ChunkSnapshotError {}

impl ChunkSnapshot {
    pub fn new(
        width: u16,
        depth: u16,
        min_y: i32,
        height: u16,
        block_state_ids: Vec<u32>,
    ) -> Result<Self, ChunkSnapshotError> {
        if width == 0 || depth == 0 || height == 0 {
            return Err(ChunkSnapshotError::ZeroDimension);
        }
        let expected = usize::from(width)
            .checked_mul(usize::from(depth))
            .and_then(|area| area.checked_mul(usize::from(height)))
            .filter(|count| *count <= MAX_SNAPSHOT_CELLS)
            .ok_or(ChunkSnapshotError::TooManyCells)?;
        if min_y.checked_add(i32::from(height) - 1).is_none() {
            return Err(ChunkSnapshotError::YRangeOverflow);
        }
        if block_state_ids.len() != expected {
            return Err(ChunkSnapshotError::IncorrectBlockCount {
                expected,
                actual: block_state_ids.len(),
            });
        }
        Ok(Self {
            width,
            depth,
            min_y,
            height,
            block_state_ids,
        })
    }

    #[must_use]
    pub const fn width(&self) -> u16 {
        self.width
    }

    #[must_use]
    pub const fn depth(&self) -> u16 {
        self.depth
    }

    #[must_use]
    pub const fn min_y(&self) -> i32 {
        self.min_y
    }

    #[must_use]
    pub const fn height(&self) -> u16 {
        self.height
    }
}

/// Per-column summary produced from an immutable snapshot.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ChunkColumnSummary {
    pub x: u16,
    pub z: u16,
    /// Highest non-air block's world-space Y coordinate.
    pub top_non_air_y: Option<i32>,
    pub non_air_blocks: u32,
}

/// Number of vertical layers processed together by one Rayon task.
///
/// The snapshot is laid out as contiguous X/Z planes for each Y layer. Grouping
/// layers keeps reads sequential instead of walking each column with a large
/// stride through the entire allocation.
const COLUMN_SUMMARY_BATCH_HEIGHT: usize = 16;

/// Computes deterministic X/Z column summaries using cache-local vertical batches.
///
/// Each Rayon task scans a small group of contiguous Y planes and produces a
/// private partial summary. Partials are merged in stable batch order; the
/// result is always ordered by Z, then X. No worker accesses Minecraft state.
#[must_use]
pub fn summarize_chunk_columns(snapshot: &ChunkSnapshot) -> Vec<ChunkColumnSummary> {
    let width = usize::from(snapshot.width);
    let depth = usize::from(snapshot.depth);
    let column_count = width * depth;
    let plane_size = column_count;
    let batch_count = usize::from(snapshot.height).div_ceil(COLUMN_SUMMARY_BATCH_HEIGHT);

    let partials: Vec<Vec<ChunkColumnSummary>> = (0..batch_count)
        .into_par_iter()
        .map(|batch| {
            let first_y = batch * COLUMN_SUMMARY_BATCH_HEIGHT;
            let end_y = (first_y + COLUMN_SUMMARY_BATCH_HEIGHT).min(usize::from(snapshot.height));
            let mut columns = (0..column_count)
                .map(|column| ChunkColumnSummary {
                    x: (column % width) as u16,
                    z: (column / width) as u16,
                    top_non_air_y: None,
                    non_air_blocks: 0,
                })
                .collect::<Vec<_>>();

            for local_y in first_y..end_y {
                let plane_start = local_y * plane_size;
                let plane = &snapshot.block_state_ids[plane_start..plane_start + plane_size];
                let world_y = snapshot.min_y + local_y as i32;
                for (column, state_id) in plane.iter().copied().enumerate() {
                    if state_id != 0 {
                        let summary = &mut columns[column];
                        summary.non_air_blocks += 1;
                        summary.top_non_air_y = Some(world_y);
                    }
                }
            }
            columns
        })
        .collect();

    let mut output = (0..column_count)
        .map(|column| ChunkColumnSummary {
            x: (column % width) as u16,
            z: (column / width) as u16,
            top_non_air_y: None,
            non_air_blocks: 0,
        })
        .collect::<Vec<_>>();

    for partial in partials {
        for (result, batch) in output.iter_mut().zip(partial) {
            result.non_air_blocks += batch.non_air_blocks;
            if batch.top_non_air_y.is_some() {
                result.top_non_air_y = batch.top_non_air_y;
            }
        }
    }
    output
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn computes_column_summaries_in_stable_z_then_x_order() {
        // 2x1 columns, three vertical cells, Y-major then Z then X.
        let snapshot = ChunkSnapshot::new(
            2,
            1,
            -4,
            3,
            vec![
                1, 0, // y=-4
                0, 2, // y=-3
                3, 0, // y=-2
            ],
        )
        .unwrap();

        assert_eq!(
            summarize_chunk_columns(&snapshot),
            vec![
                ChunkColumnSummary {
                    x: 0,
                    z: 0,
                    top_non_air_y: Some(-2),
                    non_air_blocks: 2
                },
                ChunkColumnSummary {
                    x: 1,
                    z: 0,
                    top_non_air_y: Some(-3),
                    non_air_blocks: 1
                },
            ]
        );
    }

    #[test]
    fn batched_summary_merges_vertical_batches_without_losing_counts_or_top_y() {
        let width = 3_usize;
        let depth = 2_usize;
        let height = 33_usize;
        let min_y = -16_i32;
        let mut ids = Vec::with_capacity(width * depth * height);

        for y in 0..height {
            for z in 0..depth {
                for x in 0..width {
                    // Different columns cross the 16-layer batch boundaries,
                    // including an empty column and a column whose top is in
                    // the final one-layer batch.
                    let solid = match (x, z) {
                        (0, 0) => y == 0 || y == 16 || y == 32,
                        (1, 0) => y % 3 == 0,
                        (2, 0) => false,
                        (0, 1) => y < 16,
                        (1, 1) => y >= 16,
                        (2, 1) => y == 15 || y == 31,
                        _ => unreachable!(),
                    };
                    ids.push(if solid { 7 } else { 0 });
                }
            }
        }

        let snapshot =
            ChunkSnapshot::new(width as u16, depth as u16, min_y, height as u16, ids).unwrap();
        let summaries = summarize_chunk_columns(&snapshot);

        assert_eq!(summaries.len(), width * depth);
        assert_eq!(
            summaries,
            vec![
                ChunkColumnSummary {
                    x: 0,
                    z: 0,
                    top_non_air_y: Some(16),
                    non_air_blocks: 3,
                },
                ChunkColumnSummary {
                    x: 1,
                    z: 0,
                    top_non_air_y: Some(14),
                    non_air_blocks: 11,
                },
                ChunkColumnSummary {
                    x: 2,
                    z: 0,
                    top_non_air_y: None,
                    non_air_blocks: 0,
                },
                ChunkColumnSummary {
                    x: 0,
                    z: 1,
                    top_non_air_y: Some(-1),
                    non_air_blocks: 16,
                },
                ChunkColumnSummary {
                    x: 1,
                    z: 1,
                    top_non_air_y: Some(16),
                    non_air_blocks: 17,
                },
                ChunkColumnSummary {
                    x: 2,
                    z: 1,
                    top_non_air_y: Some(15),
                    non_air_blocks: 2,
                },
            ]
        );
    }

    #[test]
    fn empty_columns_have_no_surface() {
        let snapshot = ChunkSnapshot::new(2, 2, 0, 2, vec![0; 8]).unwrap();
        assert!(
            summarize_chunk_columns(&snapshot)
                .iter()
                .all(|column| { column.top_non_air_y.is_none() && column.non_air_blocks == 0 })
        );
    }

    #[test]
    fn rejects_invalid_or_unbounded_snapshots() {
        assert_eq!(
            ChunkSnapshot::new(0, 1, 0, 1, vec![]).unwrap_err(),
            ChunkSnapshotError::ZeroDimension
        );
        assert_eq!(
            ChunkSnapshot::new(16, 16, 0, 513, vec![]).unwrap_err(),
            ChunkSnapshotError::TooManyCells
        );
        assert_eq!(
            ChunkSnapshot::new(2, 1, 0, 1, vec![1]).unwrap_err(),
            ChunkSnapshotError::IncorrectBlockCount {
                expected: 2,
                actual: 1
            }
        );
        assert_eq!(
            ChunkSnapshot::new(1, 1, i32::MAX, 2, vec![1, 2]).unwrap_err(),
            ChunkSnapshotError::YRangeOverflow
        );
    }
}
