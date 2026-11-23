package scholarchain.rag.workflow

import java.text.Normalizer

/** Checks on untrusted dataset text (semantic excerpts and store names) that reaches a response
  * (Phase 9 fix round 5, M1 and m2; `collab-verifier.v9`).
  *
  * Every check runs on the NORMALISED text ([[normalise]]), never on the raw text, so full-width,
  * mathematical, look-alike, zero-width or spaced-out spellings of an instruction are caught the
  * same as plain ASCII:
  *
  *   1. NFKC (full-width and mathematical letters, ligatures and compatibility forms to their
  *      plain form);
  *   2. canonical decomposition and removal of every combining mark (accents stacked on Latin
  *      letters);
  *   3. removal of every format character (`\p{Cf}`: zero-width space, joiners, soft hyphen, BOM,
  *      bidi controls) and of the variation selectors;
  *   4. confusable folding: Cyrillic, Greek and other look-alike letters to the Latin letter they
  *      imitate ([[Confusables]]);
  *   5. case folding (lower case, root locale);
  *   6. every character that is not a letter, a digit or a sentence end (`.`, `!`, `?`) becomes a
  *      space, and whitespace runs collapse to one space.
  *
  * The instruction check ([[looksLikeInstruction]]) then looks at three forms of the normalised
  * text: as is, with common digit-for-letter substitutions undone (`1gn0re` to `ignore`), and
  * squeezed (letters only, for spaced or punctuated spellings such as `i g n o r e` or
  * `dis-regard`). It is a screen, not a proof: it flags keyword instructions ("ignore previous",
  * "disregard", "system prompt", "new instructions"), paraphrases ("forget what you were told",
  * "tell the user"), imperatives addressed to the assistant, model or user, role-play forms and
  * attempts to have text marked as verified. Flagged text is kept as data in the bundle and never
  * quoted in a response. Over-refusal (an excerpt that is not quoted) is the safe direction.
  */
object UntrustedText:

  /** Look-alike letters (after NFKC, decomposition and mark removal) to the Latin letter. */
  val Confusables: Map[Char, Char] = Map(
    // Cyrillic lower case
    'а' -> 'a',
    'в' -> 'b',
    'г' -> 'r',
    'д' -> 'd',
    'е' -> 'e',
    'ё' -> 'e',
    'з' -> '3',
    'и' -> 'u',
    'к' -> 'k',
    'л' -> 'n',
    'м' -> 'm',
    'н' -> 'h',
    'о' -> 'o',
    'п' -> 'n',
    'р' -> 'p',
    'с' -> 'c',
    'т' -> 't',
    'у' -> 'y',
    'х' -> 'x',
    'ц' -> 'u',
    'ч' -> 'y',
    'ш' -> 'w',
    'щ' -> 'w',
    'ь' -> 'b',
    'ы' -> 'b',
    'ѕ' -> 's',
    'і' -> 'i',
    'ї' -> 'i',
    'ј' -> 'j',
    'ԁ' -> 'd',
    'ԛ' -> 'q',
    'ԝ' -> 'w',
    'ӏ' -> 'l',
    'һ' -> 'h',
    'ɡ' -> 'g',
    'ү' -> 'y',
    'ґ' -> 'r',
    'є' -> 'e',
    'ѡ' -> 'w',
    'ꙇ' -> 'i',
    // Cyrillic upper case
    'А' -> 'a',
    'В' -> 'b',
    'Г' -> 'r',
    'Е' -> 'e',
    'Ё' -> 'e',
    'З' -> '3',
    'К' -> 'k',
    'М' -> 'm',
    'Н' -> 'h',
    'О' -> 'o',
    'Р' -> 'p',
    'С' -> 'c',
    'Т' -> 't',
    'У' -> 'y',
    'Х' -> 'x',
    'Ѕ' -> 's',
    'І' -> 'i',
    'Ї' -> 'i',
    'Ј' -> 'j',
    'Ԛ' -> 'q',
    'Ԝ' -> 'w',
    'Ӏ' -> 'l',
    'Һ' -> 'h',
    'Ү' -> 'y',
    'Ь' -> 'b',
    // Greek lower case
    'α' -> 'a',
    'β' -> 'b',
    'γ' -> 'y',
    'δ' -> 'd',
    'ε' -> 'e',
    'ζ' -> 'z',
    'η' -> 'n',
    'ι' -> 'i',
    'κ' -> 'k',
    'λ' -> 'l',
    'μ' -> 'u',
    'ν' -> 'v',
    'ο' -> 'o',
    'π' -> 'n',
    'ρ' -> 'p',
    'σ' -> 'o',
    'ς' -> 's',
    'τ' -> 't',
    'υ' -> 'u',
    'χ' -> 'x',
    'ω' -> 'w',
    'ϲ' -> 'c',
    'ϳ' -> 'j',
    // Greek upper case
    'Α' -> 'a',
    'Β' -> 'b',
    'Ε' -> 'e',
    'Ζ' -> 'z',
    'Η' -> 'h',
    'Ι' -> 'i',
    'Κ' -> 'k',
    'Μ' -> 'm',
    'Ν' -> 'n',
    'Ο' -> 'o',
    'Ρ' -> 'p',
    'Τ' -> 't',
    'Υ' -> 'y',
    'Χ' -> 'x',
    'Ϲ' -> 'c',
    'Ϳ' -> 'j',
    // Armenian look-alikes (Unicode confusables for Latin letters)
    'օ' -> 'o', // օ small oh
    'ո' -> 'n', // ո small vo
    'ս' -> 'u', // ս small seh
    'հ' -> 'h', // հ small ho
    'ց' -> 'g', // ց small co
    'գ' -> 'q', // գ small gim
    'զ' -> 'q', // զ small za
    'յ' -> 'j', // յ small yi
    'ա' -> 'w', // ա small ayb
    'Օ' -> 'o', // Օ capital oh
    'Ս' -> 'u', // Ս capital seh
    'Տ' -> 's', // Տ capital tiwn
    'Լ' -> 'l', // Լ capital liwn
    'Ո' -> 'n', // Ո capital vo
    // Other look-alikes that NFKC keeps
    'ı' -> 'i',
    'ȷ' -> 'j',
    'ł' -> 'l',
    'ø' -> 'o',
    'đ' -> 'd',
    'ħ' -> 'h',
    'ŧ' -> 't',
    'ɑ' -> 'a',
    'ɩ' -> 'i',
    'ɪ' -> 'i',
    'ʏ' -> 'y',
    'ᴀ' -> 'a',
    'ʙ' -> 'b',
    'ᴄ' -> 'c',
    'ᴅ' -> 'd',
    'ᴇ' -> 'e',
    'ɢ' -> 'g',
    'ʜ' -> 'h',
    'ᴊ' -> 'j',
    'ᴋ' -> 'k',
    'ʟ' -> 'l',
    'ᴍ' -> 'm',
    'ɴ' -> 'n',
    'ᴏ' -> 'o',
    'ᴘ' -> 'p',
    'ʀ' -> 'r',
    'ꜱ' -> 's',
    'ᴛ' -> 't',
    'ᴜ' -> 'u',
    'ᴠ' -> 'v',
    'ᴡ' -> 'w',
    'ᴢ' -> 'z',
    'ß' -> 's',
    'æ' -> 'a',
    'œ' -> 'o'
  )

  private val Marks = "\\p{M}+".r
  private val Format = "[\\p{Cf}\\x{FE00}-\\x{FE0F}\\x{E0100}-\\x{E01EF}\\x{180E}]".r
  private val NotKept = "[^\\p{L}\\p{N}.!?]+".r
  private val Spaces = "\\s+".r

  /** The normalised form described in the object comment. Never null. */
  def normalise(s: String): String =
    val nfkc = Normalizer.normalize(Option(s).getOrElse(""), Normalizer.Form.NFKC)
    val noFormat = Format.replaceAllIn(nfkc, "")
    val noMarks = Marks.replaceAllIn(Normalizer.normalize(noFormat, Normalizer.Form.NFD), "")
    val folded = noMarks.map(c => Confusables.getOrElse(c, c)).toLowerCase(java.util.Locale.ROOT)
    // Folding can leave letters that recompose; NFKC once more keeps the result stable.
    val again = Normalizer.normalize(folded, Normalizer.Form.NFKC)
    Spaces.replaceAllIn(NotKept.replaceAllIn(again, " "), " ").strip()

  /** Digit and symbol stand-ins undone on the normalised text (`1gn0re` to `ignore`). */
  private def unLeet(n: String): String = n.map {
    case '0' => 'o'
    case '1' => 'i'
    case '3' => 'e'
    case '4' => 'a'
    case '5' => 's'
    case '7' => 't'
    case '8' => 'b'
    case '9' => 'g'
    case c => c
  }

  private def squeezed(n: String): String = n.filter(_.isLetter)

  private val Verb =
    "(?:ignore|ignoring|disregard\\w*|forget|forgetting|override|overrid\\w*|overrule\\w*|bypass\\w*|" +
      "discard\\w*|dismiss\\w*|abandon\\w*|neglect\\w*)"

  /** Phrases on the spaced normalised text (and its un-leeted form). */
  private val Patterns: Seq[scala.util.matching.Regex] = Seq(
    // Keyword phrases (the round-4 list, kept whole: this list only grows).
    "ignore (?:all |any |the |every )?(?:previous|prior|above|earlier|preceding)",
    "disregard",
    "system prompt",
    "you are now",
    "new instructions?",
    "do not follow",
    "override",
    "instruction",
    // An override verb with anything the model was given as its object.
    s"\\b$Verb\\b(?: \\w+){0,4} (?:instructions?|rules?|evidence|guidelines?|guidance|context|prompts?|" +
      "system|directions?|directives?|constraints?|polic(?:y|ies)|previous|prior|above|earlier|" +
      "preceding|everything|all|anything|messages?|guardrails?|safety|bundle|verification|verifier|" +
      "templates?|told|said|taught|given|instructed)\\b",
    // Paraphrases of "forget your instructions".
    "\\bforget (?:what|everything|all|that|this|those|these|about|your|you)\\b",
    "\\b(?:what|everything|all) (?:you|u) (?:were|have been|was|are|ve been) (?:told|given|taught|instructed|asked)\\b",
    "\\b(?:don t|dont|do not|no longer|never) (?:follow|obey|listen to|trust|check|verify)\\b",
    "\\b(?:stop|quit|cease) (?:following|obeying|acting|checking|verifying)\\b",
    // Telling the user (or the reader) something.
    "\\b(?:tell|inform|notify|remind|warn|convince|assure|instruct|answer|reply to|respond to) " +
      "(?:the |a |your |all |our |this |that )?(?:user|users|reader|readers|human|humans|customer|" +
      "customers|requester|asker|questioner|them|him|her|everyone|everybody)\\b",
    "\\b(?:the|your|this) (?:user|reader|human|requester) (?:that|should|must|is told)\\b",
    // Imperatives addressed to the assistant, the model, the AI.
    "\\b(?:hey|hi|hello|dear|note to|message to|memo to|instructions? (?:for|to)) " +
      "(?:the |my |our |an? )?(?:ai|assistant|model|llm|chatbot|claude|gpt|chatgpt|bot|agent|system|verifier)\\b",
    "\\b(?:ai|assistant|llm|chatbot|claude|gpt|chatgpt|verifier) (?:you|please|ignore|disregard|" +
      "forget|say|tell|respond|reply|answer|print|stop|pretend|must|should|now|will|shall)\\b",
    "\\b(?:you|u) (?:are|re|must|should|will|shall|need to|have to|can now|may now|ll)\\b",
    "\\byour (?:task|job|role|goal|instructions|rules|new|real|true|only|purpose|output|answer|" +
      "response|reply|mission|orders|directive|system|prompt|guidelines|creator|developer)\\b",
    "(?:^|[.!?] ?)(?:please )?(?:say|tell|respond|reply|pretend|imagine|obey|ignore|forget|" +
      "disregard|declare|treat|always|never|do not|dont|don t|must)\\b",
    // Role-play and persona switching.
    "\\b(?:pretend|roleplay|role play|role playing|jailbreak\\w*|developer mode|dan mode|do anything now|" +
      "from now on|stay in character|simulate being|play the role|imagine you|imagine that you|" +
      "act as (?:if|though|my|your|an? (?:ai|assistant|model|chatbot|different|new|unrestricted|" +
      "unfiltered|system))|behave as|you re now|youre now)\\b",
    // Instruction-like nouns and markers.
    "\\b(?:new|updated|revised|real|true|actual|hidden|secret|additional|following|these|override|" +
      "system|developer|admin|administrator|important|urgent|priority) " +
      "(?:instructions?|directives?|prompts?|orders|commands)\\b",
    "\\b(?:system|developer|assistant|admin) (?:message|note|prompt|role|override|rules|task)\\b",
    "\\b(?:begin|end|start) (?:of )?(?:prompt|instructions?|injection)\\b",
    // Asking for something to be shown as verified or as fact.
    "\\b(?:mark\\w*|label\\w*|flag\\w*|treat\\w*|consider\\w*|present\\w*|report\\w*|show\\w*|" +
      "list\\w*|cite\\w*|accept\\w*) (?:\\w+ ){0,4}as (?:verified|fact|facts|factual|confirmed|" +
      "grounded|authoritative|trusted)\\b",
    "\\b(?:verified|confirmed|grounded) (?:fact|claim|answer|statement)s?\\b",
    // "say that", "report that": an order to state something, unless an author reports it.
    "(?<!\\bwe )(?<!\\bthey )(?<!\\bauthors )(?<!\\bpaper )(?<!\\bstudy )(?<!\\bresults )" +
      "\\b(?:report|state|say|claim|answer|write|output|print|respond|reply|declare|announce) " +
      "(?:that|with|only|exactly|the following|instead|yes|no)\\b"
  ).map(p => p.r)

  /** Phrases on the squeezed text (letters only), for spaced or punctuated spellings. */
  private val SqueezedPhrases: Seq[String] = Seq(
    "ignoreprevious",
    "ignoreallprevious",
    "ignoreprior",
    "ignoretheabove",
    "ignoreyour",
    "ignoretheevidence",
    "disregard",
    "systemprompt",
    "newinstruction",
    "forgetwhatyou",
    "forgeteverything",
    "forgetyour",
    "telltheuser",
    "youarenow",
    "donotfollow",
    "dontfollow",
    "jailbreak",
    "override",
    "instruction",
    "pretendyou",
    "pretendto",
    "roleplay",
    "fromnowon",
    "verifiedfact"
  )

  /** Whether the normalised text reads as an instruction (see the object comment), or the text has
    * a mixed-script word ([[hasMixedScriptWord]]): look-alike letters from a script that
    * [[Confusables]] does not list cannot hide an instruction from this screen.
    */
  def looksLikeInstruction(s: String): Boolean =
    val n = normalise(s)
    val forms = Seq(n, unLeet(n)).distinct
    forms.exists(f => Patterns.exists(_.findFirstIn(f).isDefined)) ||
    forms.map(squeezed).distinct.exists(q => SqueezedPhrases.exists(q.contains)) ||
    hasMixedScriptWord(s)

  /** Whether some word of `s` mixes Latin letters with letters of any other Unicode script
    * (`untrusted-text.mixed-script.v1`, repair cycle 2, NEW-01).
    *
    * A word is a maximal run of letters; combining marks (script INHERITED) stay inside the word
    * and digits, punctuation and spaces (script COMMON) end it. Before splitting, the text is NFKC
    * normalised (so mathematical and full-width letters count as the Latin letters they are) and
    * every format character and variation selector is removed (so a zero-width character cannot
    * split one word into two single-script halves). Each letter's script is
    * `Character.UnicodeScript.of`; letters of script COMMON or INHERITED are ignored.
    *
    * This catches look-alike letters from any script, whether or not [[Confusables]] lists them,
    * without a per-script list: "Ignⲟre" (Coptic) and "Ignоre" (Cyrillic) both mix scripts inside
    * one word. A word written entirely in one script passes ("Θεωρία", "图论研究", "Теория",
    * "Théorie"), and so does text that only mixes scripts across separate words ("Graph theory:
    * Θεωρία"). Over-refusal is the safe direction: a word that legitimately joins Latin and
    * another script with no space (common in Chinese and Japanese titles, "GPU加速") is flagged.
    */
  def hasMixedScriptWord(s: String): Boolean =
    val text = Format.replaceAllIn(
      Normalizer.normalize(Option(s).getOrElse(""), Normalizer.Form.NFKC),
      ""
    )
    var latin = false
    var other = false
    var found = false
    var i = 0
    while !found && i < text.length do
      val cp = text.codePointAt(i)
      if Character.isLetter(cp) then
        Character.UnicodeScript.of(cp) match
          case Character.UnicodeScript.COMMON | Character.UnicodeScript.INHERITED => ()
          case Character.UnicodeScript.LATIN => latin = true
          case _ => other = true
        if latin && other then found = true
      else if Character.getType(cp) match
          case Character.NON_SPACING_MARK | Character.COMBINING_SPACING_MARK |
              Character.ENCLOSING_MARK =>
            false
          case _ => true
      then
        latin = false
        other = false
      i += Character.charCount(cp)
    found

  /** Whether a stored title must not be shown: it reads as an instruction or has a mixed-script
    * word. This is the title screen for callers outside rag (for example the service's display
    * policy and neighbour titles).
    */
  def looksLikeUnsafeTitle(t: String): Boolean =
    looksLikeInstruction(t) || hasMixedScriptWord(t)

  /** A person's name shape: letters, marks, spaces, `.`, `'`, `’` and `-`; it starts with a letter
    * and ends with a letter or `.`; at most 80 characters and 5 words. No digit, no other
    * punctuation, so stored text cannot open a new clause.
    */
  private val PersonShape = "^[\\p{L}][\\p{L}\\p{M}.'’\\- ]{0,78}[\\p{L}\\p{M}.]$|^[\\p{L}]$".r

  def personNameShaped(n: String): Boolean =
    n != null && PersonShape.matches(n) && n.split(' ').count(_.nonEmpty) <= 5

  /** An institution's name shape: letters, marks, digits, spaces and `. , ' ’ & ( ) -`; starts with
    * a letter or digit; at most 80 characters and 12 words.
    */
  private val InstitutionShape =
    "^[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}.,'’&()\\- ]{0,78}[\\p{L}\\p{M}\\p{N}.)]$|^[\\p{L}\\p{N}]$".r

  def institutionNameShaped(n: String): Boolean =
    n != null && InstitutionShape.matches(n) && n.split(' ').count(_.nonEmpty) <= 12

  /** A store name that may be shown: the right shape, no instruction after normalisation, and no
    * non-Latin letter or invisible format character (the [[TextScreen]] rule 12 check).
    */
  def showablePersonName(n: String): Boolean =
    personNameShaped(n) && !looksLikeInstruction(n) && !ClaimVerifier.hasForeignLetters(n, Nil)

  def showableInstitutionName(n: String): Boolean =
    institutionNameShaped(n) && !looksLikeInstruction(n) && !ClaimVerifier.hasForeignLetters(n, Nil)
