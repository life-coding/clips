//go:build darwin

package report

// maxRSSUnit은 getrusage의 ru_maxrss 단위다. macOS는 바이트다
// (man 2 getrusage: "maximum resident set size" in bytes).
const maxRSSUnit = 1
