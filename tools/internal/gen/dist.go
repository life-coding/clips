package gen

import (
	"math"
	"math/rand/v2"
	"strconv"
)

// weighted는 미리 계산한 누적 가중치로 값을 뽑는다.
//
// 뽑을 때 할당하지 않는다. 값은 []byte로 미리 만들어 두고 append로만 쓴다
// (AGENTS.md §5.6).
type weighted struct {
	values [][]byte
	cum    []float64 // 마지막 원소가 1.0
}

func newWeighted(values [][]byte, weights []float64) *weighted {
	if len(values) == 0 {
		return &weighted{}
	}
	total := 0.0
	for _, w := range weights {
		total += w
	}
	cum := make([]float64, len(values))
	acc := 0.0
	for i := range values {
		acc += weights[i]
		cum[i] = acc / total
	}
	cum[len(cum)-1] = 1.0
	return &weighted{values: values, cum: cum}
}

// newZipf는 values에 Zipf(순위^-s) 가중치를 준다.
//
// math/rand/v2에는 Zipf가 없다. 누적표를 미리 만들어 이분 탐색한다.
func newZipf(values [][]byte, s float64) *weighted {
	w := make([]float64, len(values))
	for i := range values {
		w[i] = 1.0 / math.Pow(float64(i+1), s)
	}
	return newWeighted(values, w)
}

func (w *weighted) empty() bool { return len(w.values) == 0 }

// pickIndex는 [0,1) 난수 하나로 색인을 고른다.
func (w *weighted) pickIndex(u float64) int {
	lo, hi := 0, len(w.cum)-1
	for lo < hi {
		mid := int(uint(lo+hi) >> 1)
		if w.cum[mid] <= u {
			lo = mid + 1
		} else {
			hi = mid
		}
	}
	return lo
}

func (w *weighted) pick(r *rand.Rand) []byte {
	if w.empty() {
		return nil
	}
	return w.values[w.pickIndex(r.Float64())]
}

// WeightedValue는 "값=가중치" 형태의 분포 지정 한 항목이다.
type WeightedValue struct {
	Value  string
	Weight float64
}

func buildWeighted(items []WeightedValue) *weighted {
	values := make([][]byte, 0, len(items))
	weights := make([]float64, 0, len(items))
	for _, it := range items {
		values = append(values, []byte(it.Value))
		weights = append(weights, it.Weight)
	}
	return newWeighted(values, weights)
}

// appendUint는 할당 없이 10진수를 붙인다.
func appendUint(dst []byte, v uint64) []byte {
	return strconv.AppendUint(dst, v, 10)
}
