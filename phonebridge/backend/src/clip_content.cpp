#include "clip_content.hpp"

bool Clip::imageType(const QString &mime) {
  return mime == "image/png" || mime == "image/jpeg" || mime == "image/gif" ||
         mime == "image/webp";
}
namespace {
bool imageMatches(const QString &mime, const QByteArray &raw) {
  if (mime == "image/png")
    return raw.startsWith(QByteArray::fromHex("89504e470d0a1a0a"));
  if (mime == "image/jpeg")
    return raw.startsWith(QByteArray::fromHex("ffd8ff"));
  if (mime == "image/gif")
    return raw.startsWith("GIF87a") || raw.startsWith("GIF89a");
  return mime == "image/webp" && raw.startsWith("RIFF") &&
         raw.mid(8, 4) == "WEBP";
}
} // namespace
Obj Clip::parse(const Obj &packet) {
  if (packet.contains("clip") && !packet["clip"].isObject())
    return {};
  const Obj obj = packet.contains("clip") ? packet["clip"].toObject()
                                          : Obj{{"text", packet["text"]}};
  const auto text = obj["text"].toString(), html = obj["html"].toString();
  const bool image = obj["image"].toBool();
  if ((obj.contains("files") && !obj["files"].isArray()) ||
      (obj.contains("image") && !obj["image"].isBool()) ||
      (obj.contains("html") && !obj["html"].isString()) ||
      (obj.contains("text") && !obj["text"].isString()))
    return {};
  const auto files = obj["files"].toArray();
  if (text.toUtf8().size() > textLimit || html.toUtf8().size() > htmlLimit)
    return {};
  if (files.isEmpty()) {
    if (image || text.isEmpty())
      return {};
    Obj result{{"text", text}};
    if (!html.isEmpty())
      result["html"] = html;
    return result;
  }
  if (!text.isEmpty() || !html.isEmpty() || files.size() > 8 ||
      (image && files.size() != 1))
    return {};
  static const QRegularExpression mimePattern(
      "^[a-z0-9][a-z0-9.+_-]{0,63}/[a-z0-9][a-z0-9.+_-]{0,63}$");
  static const QRegularExpression unsafeName(
      QStringLiteral("[/\\\\\\x{0000}-\\x{001f}\\x{007f}-\\x{009f}]"));
  Arr normalized;
  qsizetype size = 0;
  for (const auto &entry : files) {
    const auto f = entry.toObject();
    const auto name = f["name"].toString(), mime = f["mime"].toString();
    if (name.trimmed().isEmpty() || name == "." || name == ".." ||
        name.toUtf8().size() > 200 || unsafeName.match(name).hasMatch() ||
        !mimePattern.match(mime).hasMatch() || !f["data"].isString())
      return {};
    const auto encoded = f["data"].toString().toLatin1();
    if (encoded.size() > 4 * ((binaryLimit + 2) / 3))
      return {};
    const auto raw = QByteArray::fromBase64Encoding(
        encoded, QByteArray::AbortOnBase64DecodingErrors);
    if (!raw || raw.decoded.toBase64() != encoded ||
        (size += raw.decoded.size()) > binaryLimit ||
        (image && !imageMatches(mime, raw.decoded)))
      return {};
    normalized.append(Obj{{"name", name},
                          {"mime", mime},
                          {"data", QString::fromLatin1(encoded)}});
  }
  return {{"files", normalized}, {"image", image}};
}
Obj Clip::packet(const Obj &content) {
  if (content.isEmpty())
    return {};
  if (content.size() == 1 && content.contains("text"))
    return content;
  Obj p{{"clip", content}};
  if (content.contains("text"))
    p["text"] = content["text"];
  return p;
}
QString Clip::title(const Obj &c) {
  if (c.contains("text"))
    return c["text"].toString();
  QStringList names;
  for (auto file : c["files"].toArray())
    names << file.toObject()["name"].toString();
  return names.join(", ");
}
QString Clip::format(const Obj &c) {
  if (c["image"].toBool())
    return "Image";
  if (c.contains("files"))
    return "Files";
  return c.contains("html") ? "Formatted text" : "Text";
}
