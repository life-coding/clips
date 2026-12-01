package opsapi

// Int64, Float64, Str, Uint32는 선택 필드를 채울 때 쓰는 포인터 도움 함수다.
// null(= 모른다)과 0(= 값이 0이다)을 섞지 않기 위해 포인터를 쓴다.
func Int64(v int64) *int64       { return &v }
func Float64(v float64) *float64 { return &v }
func Str(v string) *string       { return &v }
func Uint32(v uint32) *uint32    { return &v }
