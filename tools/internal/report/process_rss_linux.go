//go:build linux

package report

// maxRSSUnit은 getrusage의 ru_maxrss 단위다. 리눅스는 KiB다
// (man 2 getrusage: "in kilobytes").
const maxRSSUnit = 1024
