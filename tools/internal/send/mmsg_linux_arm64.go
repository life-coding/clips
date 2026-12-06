//go:build linux

package send

// sysSendmmsg는 sendmmsg(2)의 시스템 호출 번호다(include/uapi/asm-generic/unistd.h). 표준
// syscall 패키지는 이 번호를 내보내지 않는다(동결된 표).
const sysSendmmsg = 269
