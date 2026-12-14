;; Row 0 is a sentinel. Live rows are eight 32-bit fields starting at byte 32.
;; Table entries are pointers into the rows. Reset the table between passes.
;; A horizontal pass extends widths, then a vertical pass extends top depths.
;; Equality checks cover all non-axis fields, including light and material.
(module
 (memory (export "memory") 8)
 (func (export "pass") (param $count i32) (param $slots i32) (param $mask i32) (param $vertical i32)
 (local $r i32)(local $p i32)(local $k i32)(local $i i32)(local $a i32)(local $b i32)(local $f i32)(local $l i32)(local $e i32)
 (memory.fill (local.get $slots) (i32.const 0) (i32.shl (i32.add (local.get $mask) (i32.const 1)) (i32.const 2)))
 (local.set $e (select (i32.const 20)(i32.const 16)(local.get $vertical)))
 (local.set $l (i32.xor (local.get $e)(i32.const 4)))
 (loop $next
   (local.set $r (i32.add (local.get $r)(i32.const 32)))
   (block $skip
    (local.set $f (i32.load offset=12 (local.get $r)))
    (br_if $skip (i32.ge_u (local.get $f)(i32.const 6)))
    (br_if $skip (i32.and (local.get $vertical)(i32.ne (local.get $f)(i32.const 2))))
    (local.set $a (select (i32.const 8)(i32.const 0)(i32.or (local.get $vertical)(i32.lt_u (local.get $f)(i32.const 2)))))
    (local.set $b (i32.xor(local.get $a)(i32.const 8)))
    (local.set $k (i32.mul (i32.const 2654435761)
      (i32.add (i32.mul (i32.const 257) (i32.load (i32.add(local.get $r)(local.get $b))))
       (i32.add (i32.load offset=4 (local.get $r)) (i32.mul (i32.const 193)(i32.load offset=24 (local.get $r)))))))
    (local.set $k (i32.xor(local.get $k)(i32.shr_u(local.get $k)(i32.const 16))))
    (block $new
     (loop $probe
      (local.set $i (i32.add (local.get $slots)(i32.shl(i32.and(local.get $k)(local.get $mask))(i32.const 2))))
      (local.set $p (i32.load(local.get $i)))
      (br_if $new (i32.eqz(local.get $p)))
      (local.set $k (i32.add(local.get $k)(i32.const 1)))
      (br_if $probe (i32.ne(local.get $f)(i32.load offset=12 (local.get $p))))
      (br_if $probe (i64.ne(i64.load offset=24(local.get $r))(i64.load offset=24(local.get $p))))
      (br_if $probe (i32.ne(i32.load offset=4(local.get $r))(i32.load offset=4(local.get $p))))
      (br_if $probe (i32.ne(i32.load(i32.add(local.get $r)(local.get $b)))(i32.load(i32.add(local.get $p)(local.get $b)))))
      (br_if $probe (i32.ne(i32.load(i32.add(local.get $r)(local.get $l)))(i32.load(i32.add(local.get $p)(local.get $l)))))
      (br_if $new (i32.ne(i32.load(i32.add(local.get $r)(local.get $a)))(i32.add(i32.load(i32.add(local.get $p)(local.get $a)))(i32.load(i32.add(local.get $p)(local.get $e))))))
      (i32.store(i32.add(local.get $p)(local.get $e))(i32.add(i32.load(i32.add(local.get $r)(local.get $e)))(i32.load(i32.add(local.get $p)(local.get $e)))))
      (i32.store offset=12(local.get $r)(i32.const -1))
      (br $skip)))
    (i32.store (local.get $i) (local.get $r)))
   (br_if $next (i32.lt_u (local.get $r)(i32.shl(local.get $count)(i32.const 5)))))))
