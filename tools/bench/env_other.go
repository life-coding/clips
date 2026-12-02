//go:build !linux

package main

// freeBytes는 리눅스 밖에서는 모른다(-1). 측정 환경은 리눅스다(I1 §측정 환경).
func freeBytes(string) int64 { return -1 }
