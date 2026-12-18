package invite

import (
	"math/big"
	"strings"
)

// alphabet is base 58 as Bitcoin uses it: letters and digits without 0, O, I and l.
const alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

var fiftyEight = big.NewInt(58)

func isBase58(r rune) bool {
	return r < 0x80 && strings.IndexByte(alphabet, byte(r)) >= 0
}

// encodeBase58 writes b as a big-endian number in exactly width digits.
func encodeBase58(b []byte, width int) string {
	n := new(big.Int).SetBytes(b)
	out := make([]byte, width)
	rem := new(big.Int)
	for i := width - 1; i >= 0; i-- {
		n.QuoRem(n, fiftyEight, rem)
		out[i] = alphabet[rem.Int64()]
	}
	return string(out)
}

// decodeBase58 reads digits as a big-endian number of exactly size bytes. It reports false
// if the number does not fit. Every character of digits must be in the alphabet.
func decodeBase58(digits string, size int) ([]byte, bool) {
	n := new(big.Int)
	for i := 0; i < len(digits); i++ {
		n.Mul(n, fiftyEight)
		n.Add(n, big.NewInt(int64(strings.IndexByte(alphabet, digits[i]))))
	}
	if n.BitLen() > 8*size {
		return nil, false
	}
	return n.FillBytes(make([]byte, size)), true
}

// dropIgnorable removes what chat applications, mail programs and people add around or
// inside a pasted code. With keepLegacy set it keeps '-' and '_', which are data in a
// version 1 code.
func dropIgnorable(s string, keepLegacy bool) string {
	return strings.Map(func(r rune) rune {
		if keepLegacy && (r == '-' || r == '_') {
			return r
		}
		if ignorable(r) {
			return -1
		}
		return r
	}, s)
}

// ignorable reports whether r is whitespace, a control or formatting character, or
// punctuation such as quotes, brackets, backticks and dashes. InviteCode.ignorable on the
// Java side lists the same ranges.
func ignorable(r rune) bool {
	switch {
	case r <= 0x20, r == 0x7f: // ASCII controls and space
	case r >= 0x21 && r <= 0x2f, r >= 0x3a && r <= 0x40, r >= 0x5b && r <= 0x60, r >= 0x7b && r <= 0x7e: // ASCII punctuation
	case r >= 0x80 && r <= 0xa0: // C1 controls and the no-break space
	case r == 0xab, r == 0xad, r == 0xb4, r == 0xbb: // guillemets, soft hyphen, acute accent
	case r >= 0x2000 && r <= 0x206f: // typographic spaces, dashes, curly quotes, zero-width and direction marks
	case r >= 0x3000 && r <= 0x303f: // ideographic space and CJK brackets
	case r == 0xfeff: // byte order mark
	default:
		return false
	}
	return true
}

// longerThan reports whether s has more than limit UTF-16 code units, which is how Java
// measures a string. It reads s only when the byte length does not settle the question.
func longerThan(s string, limit int) bool {
	// A code unit takes at least one byte and at most three.
	if len(s) <= limit {
		return false
	}
	if len(s) > 3*limit {
		return true
	}
	units := 0
	for _, r := range s {
		units++
		if r > 0xffff {
			units++
		}
	}
	return units > limit
}
