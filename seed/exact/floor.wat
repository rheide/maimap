(module
  ;; Java Edition 1.21.1 Overworld bedrock_floor vertical gradient.
  ;; Returns a bit mask for y = -64 .. -60. This is one surface rule only.
  (memory (export "memory") 1)
  (global $lo (mut i64) (i64.const 0))
  (global $hi (mut i64) (i64.const 0))
  (func $mix (param $s i64) (result i64)
    (local.set $s (i64.mul (i64.xor (local.get $s) (i64.shr_u (local.get $s) (i64.const 30))) (i64.const 0xbf58476d1ce4e5b9)))
    (local.set $s (i64.mul (i64.xor (local.get $s) (i64.shr_u (local.get $s) (i64.const 27))) (i64.const 0x94d049bb133111eb)))
    (i64.xor (local.get $s) (i64.shr_u (local.get $s) (i64.const 31))))
  (func $output (param $a i64) (param $b i64) (result i64)
    (i64.add (local.get $a) (i64.rotl (i64.add (local.get $a) (local.get $b)) (i64.const 17))))
  ;; Positional factory takes two consecutive xoroshiro128++ outputs.
  (func $fork (param $a i64) (param $b i64)
    (global.set $lo (call $output (local.get $a) (local.get $b)))
    (local.set $b (i64.xor (local.get $b) (local.get $a)))
    (local.set $a (i64.xor (i64.rotl (local.get $a) (i64.const 49))
      (i64.xor (local.get $b) (i64.shl (local.get $b) (i64.const 21)))))
    (global.set $hi (call $output (local.get $a) (i64.rotl (local.get $b) (i64.const 28)))))
  (func (export "seed") (param $s i64)
    (local.set $s (i64.xor (local.get $s) (i64.const 0x6a09e667f3bcc909)))
    (call $fork (call $mix (local.get $s)) (call $mix (i64.add (local.get $s) (i64.const 0x9e3779b97f4a7c15))))
    ;; MD5 of the UTF-8 resource location minecraft:bedrock_floor, big endian.
    (call $fork (i64.xor (global.get $lo) (i64.const 0xbbf7928b7bf1d285))
                (i64.xor (global.get $hi) (i64.const 0xc4dc7cf90e1b3b94))))
  (func $mask (export "mask") (param $x i32) (param $z i32) (result i32)
    (local $base i64)(local $p i64)(local $bits i32)(local $i i32)
    ;; Only X multiplies in 32 bits before sign extension.
    (local.set $base (i64.xor (i64.extend_i32_s (i32.mul (local.get $x) (i32.const 3129871)))
      (i64.mul (i64.extend_i32_s (local.get $z)) (i64.const 116129781))))
    (local.set $bits (i32.const 1))
    (loop $layer
      (local.set $i (i32.add (local.get $i) (i32.const 1)))
      (local.set $p (i64.xor (local.get $base) (i64.extend_i32_s (i32.sub (local.get $i) (i32.const 64)))))
      (local.set $p (i64.mul (local.get $p) (i64.add (i64.mul (local.get $p) (i64.const 42317861)) (i64.const 11))))
      (local.set $p (call $output (i64.xor (global.get $lo) (i64.shr_s (local.get $p) (i64.const 16))) (global.get $hi)))
      ;; nextFloat < (5-i)/5, compared as integers with no rounding.
      (if (i32.lt_u (i32.mul (i32.wrap_i64 (i64.shr_u (local.get $p) (i64.const 40))) (i32.const 5))
          (i32.shl (i32.sub (i32.const 5) (local.get $i)) (i32.const 24)))
        (then (local.set $bits (i32.or (local.get $bits) (i32.shl (i32.const 1) (local.get $i))))))
      (br_if $layer (i32.lt_u (local.get $i) (i32.const 4))))
    (local.get $bits))
  (func (export "chunk") (param $cx i32) (param $cz i32)
    (local $i i32)
    (loop $col
      (i32.store8 (local.get $i) (call $mask
        (i32.add (i32.shl (local.get $cx) (i32.const 4)) (i32.and (local.get $i) (i32.const 15)))
        (i32.add (i32.shl (local.get $cz) (i32.const 4)) (i32.shr_u (local.get $i) (i32.const 4)))))
      (local.set $i (i32.add (local.get $i) (i32.const 1)))
      (br_if $col (i32.lt_u (local.get $i) (i32.const 256)))))
)
