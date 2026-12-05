#pragma once
#include "common.hpp"

namespace Clip {
constexpr int binaryLimit = 2 * 1024 * 1024, textLimit = 24 * 1024,
              htmlLimit = 96 * 1024;
Obj parse(const Obj &packet);
Obj packet(const Obj &content);
QString title(const Obj &content);
QString format(const Obj &content);
bool imageType(const QString &mime);
} // namespace Clip
