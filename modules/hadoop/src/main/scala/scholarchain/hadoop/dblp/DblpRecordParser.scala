package scholarchain.hadoop.dblp

import scholarchain.hadoop.common.{RejectReason, Rejects}

import java.io.StringReader
import java.text.Normalizer
import javax.xml.stream.{XMLInputFactory, XMLStreamConstants, XMLStreamException, XMLStreamReader}
import scala.util.control.NonFatal

/** One author or editor slot. `name` is Unicode NFC with collapsed whitespace. */
final case class DblpPerson(name: String, orcid: Option[String])

/** The fields of one dblp record. Repeated elements keep document order. */
final case class DblpRecord(
    tag: String,
    key: Option[String],
    mdate: Option[String],
    publtype: Option[String],
    title: Option[String],
    authors: Seq[DblpPerson],
    editors: Seq[DblpPerson],
    year: Option[String],
    booktitle: Option[String],
    journal: Option[String],
    crossref: Option[String],
    school: Option[String],
    publisher: Option[String],
    ee: Seq[String],
    urls: Seq[String]
)

/** Parses the XML of one complete record. Holds a factory, so create one per task, not one per JVM.
  * DTD processing and external entities are off, so a record can never load anything.
  */
final class DblpRecordParser:
  private val factory: XMLInputFactory =
    val f = XMLInputFactory.newDefaultFactory()
    f.setProperty(XMLInputFactory.SUPPORT_DTD, java.lang.Boolean.FALSE)
    f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, java.lang.Boolean.FALSE)
    f.setProperty(XMLInputFactory.IS_COALESCING, java.lang.Boolean.TRUE)
    f

  /** `xml` is the record as decoded text, with entities not yet resolved. */
  def parse(
      xml: String,
      declared: Map[String, String],
      maxExpandedChars: Int = Int.MaxValue
  ): Either[Rejects.Rejection, DblpRecord] =
    DblpEntities.resolveBounded(xml, declared, maxExpandedChars) match
      case DblpEntities.Resolution.Undefined(name) =>
        Left(Rejects.record(RejectReason.UndefinedEntity, s"undefined entity: $name"))
      case DblpEntities.Resolution.TooLarge =>
        Left(
          Rejects.record(
            RejectReason.RecordTooLarge,
            s"entity expansion passed the limit of $maxExpandedChars"
          )
        )
      case DblpEntities.Resolution.Resolved(resolved) => parseResolved(resolved)

  private def parseResolved(xml: String): Either[Rejects.Rejection, DblpRecord] =
    try
      val reader = factory.createXMLStreamReader(new StringReader(xml))
      try read(reader)
      finally reader.close()
    catch
      case e: XMLStreamException =>
        val where =
          Option(e.getLocation).fold("")(l => s" at ${l.getLineNumber}:${l.getColumnNumber}")
        Left(Rejects.record(RejectReason.MalformedXml, s"XML not well formed$where"))
      case NonFatal(_) =>
        Left(Rejects.record(RejectReason.MalformedXml, "XML not well formed"))

  private def read(reader: XMLStreamReader): Either[Rejects.Rejection, DblpRecord] =
    var tag = ""
    var key = Option.empty[String]
    var mdate = Option.empty[String]
    var publtype = Option.empty[String]
    var title = Option.empty[String]
    val authors = Vector.newBuilder[DblpPerson]
    val editors = Vector.newBuilder[DblpPerson]
    var year = Option.empty[String]
    var booktitle = Option.empty[String]
    var journal = Option.empty[String]
    var crossref = Option.empty[String]
    var school = Option.empty[String]
    var publisher = Option.empty[String]
    val ee = Vector.newBuilder[String]
    val urls = Vector.newBuilder[String]

    var depth = 0
    var field = ""
    var orcid = Option.empty[String]
    val text = new java.lang.StringBuilder()

    while reader.hasNext do
      reader.next() match
        case XMLStreamConstants.START_ELEMENT =>
          depth += 1
          if depth == 1 then
            tag = reader.getLocalName
            key = attribute(reader, "key")
            mdate = attribute(reader, "mdate")
            publtype = attribute(reader, "publtype")
          else if depth == 2 then
            field = reader.getLocalName
            orcid = attribute(reader, "orcid")
            text.setLength(0)
        case XMLStreamConstants.CHARACTERS | XMLStreamConstants.CDATA | XMLStreamConstants.SPACE |
            XMLStreamConstants.ENTITY_REFERENCE =>
          if depth >= 2 then text.append(reader.getText)
        case XMLStreamConstants.END_ELEMENT =>
          if depth == 2 then
            val value = DblpRecordParser.clean(text.toString)
            field match
              case "author" => if value.nonEmpty then authors += DblpPerson(value, orcid)
              case "editor" => if value.nonEmpty then editors += DblpPerson(value, orcid)
              case "title" => if title.isEmpty && value.nonEmpty then title = Some(value)
              case "year" => if year.isEmpty && value.nonEmpty then year = Some(value)
              case "booktitle" =>
                if booktitle.isEmpty && value.nonEmpty then booktitle = Some(value)
              case "journal" => if journal.isEmpty && value.nonEmpty then journal = Some(value)
              case "crossref" => if crossref.isEmpty && value.nonEmpty then crossref = Some(value)
              case "school" => if school.isEmpty && value.nonEmpty then school = Some(value)
              case "publisher" =>
                if publisher.isEmpty && value.nonEmpty then publisher = Some(value)
              case "ee" => if value.nonEmpty then ee += value
              case "url" => if value.nonEmpty then urls += value
              case _ => ()
          depth -= 1
        case _ => ()

    Right(
      DblpRecord(
        tag,
        key,
        mdate,
        publtype,
        title,
        authors.result(),
        editors.result(),
        year,
        booktitle,
        journal,
        crossref,
        school,
        publisher,
        ee.result(),
        urls.result()
      )
    )

  private def attribute(reader: XMLStreamReader, name: String): Option[String] =
    Option(reader.getAttributeValue(null, name)).map(DblpRecordParser.clean).filter(_.nonEmpty)

object DblpRecordParser:
  private val Whitespace = "\\s+".r

  /** NFC, with each whitespace run (including line breaks in multiline titles) one space. */
  def clean(s: String): String =
    Normalizer.normalize(Whitespace.replaceAllIn(s, " ").strip(), Normalizer.Form.NFC)
