package tmpl

import (
	"math"
	"math/rand/v2"
)

// picker는 [0, n) 색인 하나를 고른다. 시작 때 만들고 생성 중에는 읽기만 한다.
//
// 균등 분포는 표 없이 IntN 하나로 끝낸다(카디널리티 100만이면 누적표가 8 MB다).
// Zipf·가중치만 누적표를 만들어 이분 탐색한다. math/rand/v2에는 Zipf가 없다.
type picker struct {
	n   int
	cum []float64 // nil이면 균등. 마지막 원소가 1.0
}

func uniformPicker(n int) picker { return picker{n: n} }

func weightedPicker(weights []float64) picker {
	total := 0.0
	for _, w := range weights {
		total += w
	}
	cum := make([]float64, len(weights))
	acc := 0.0
	for i, w := range weights {
		acc += w
		cum[i] = acc / total
	}
	if len(cum) > 0 {
		cum[len(cum)-1] = 1.0
	}
	return picker{n: len(weights), cum: cum}
}

// zipfPicker는 순위 i(0부터)에 (i+1)^-s 가중치를 준다.
func zipfPicker(n int, s float64) picker {
	w := make([]float64, n)
	for i := range w {
		w[i] = 1.0 / math.Pow(float64(i+1), s)
	}
	return weightedPicker(w)
}

func distPicker(n int, dist string, s float64) picker {
	if dist == DistZipf {
		if s <= 1 {
			s = defaultZipfS
		}
		return zipfPicker(n, s)
	}
	return uniformPicker(n)
}

// defaultZipfS는 spec의 zipf_s 기본값이다.
const defaultZipfS = 1.2

func (p *picker) pick(r *rand.Rand) int {
	if p.cum == nil {
		if p.n <= 1 {
			return 0
		}
		return r.IntN(p.n)
	}
	u := r.Float64()
	lo, hi := 0, len(p.cum)-1
	for lo < hi {
		mid := int(uint(lo+hi) >> 1)
		if p.cum[mid] <= u {
			lo = mid + 1
		} else {
			hi = mid
		}
	}
	return lo
}
