// Package journal implements the local append-only journal shared by the data path
// processes (writer: ingest, readers: store, realtime, forwarder, archive).
//
// The record and segment formats are defined in spec/journal. See docs/architecture.md §4.3.
package journal
