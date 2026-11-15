"""Static admission for a finite, continuous one or two pointer gesture."""

import math
from typing import Any

from .protocol import Fault

MAX_POINTERS = 2
MAX_GESTURE_MS = 60000


def validate_pointers(value: Any, timeout: int) -> None:
    def reject(message: str) -> None:
        raise Fault(
            "arguments",
            message + "; use, for example, "
            "androidctl timeline '[[[0,10,10],[100,20,20]]]' --timeout 5s",
        )

    if not isinstance(value, list) or not 1 <= len(value) <= MAX_POINTERS:
        reject("A gesture requires one or two pointer keyframe arrays")
    lifetimes = []
    for keys in value:
        if not isinstance(keys, list) or len(keys) < 2:
            reject("Each pointer requires at least two [timeMs,x,y] keyframes")
        previous = -1
        for key in keys:
            if not isinstance(key, list) or len(key) != 3:
                reject("A keyframe must be [timeMs,x,y]")
            time = key[0]
            if (
                type(time) is not int
                or not 0 <= time <= MAX_GESTURE_MS
                or time <= previous
            ):
                reject(
                    "Pointer times must be strictly increasing integers in 0..60000 ms"
                )
            for number in key[1:]:
                try:
                    valid = (
                        type(number) in (int, float)
                        and math.isfinite(number)
                        and abs(number) <= 3.4028234663852886e38
                    )
                except OverflowError:
                    valid = False
                if not valid:
                    reject("Pointer coordinates must be finite display numbers")
            previous = time
        lifetimes.append((keys[0][0], keys[-1][0]))
    if lifetimes[0][0] != 0 or (
        len(lifetimes) == 2 and lifetimes[1][0] > lifetimes[0][1]
    ):
        reject("The first pointer must start at zero; lifetimes must form one stream")
    if max(end for _, end in lifetimes) > timeout:
        reject("The whole gesture duration must fit the request timeout")
