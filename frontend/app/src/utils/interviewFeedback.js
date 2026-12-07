const stripFollowUpPrefix = (content = "") => {
  return String(content || "").trim().replace(/^(追问|问题)[:：]\s*/u, "");
};

const trimPartialFeedbackStart = (content = "") => {
  const text = String(content || "");
  const fullStartIndex = text.search(/<FEEDBACK>/i);
  if (fullStartIndex !== -1) {
    return text.slice(0, fullStartIndex);
  }

  const upperText = text.toUpperCase();
  const feedbackTag = "<FEEDBACK>";
  const searchStart = Math.max(0, text.length - feedbackTag.length + 1);
  for (let index = searchStart; index < text.length; index += 1) {
    const tail = upperText.slice(index);
    if (feedbackTag.startsWith(tail)) {
      return text.slice(0, index);
    }
  }

  return text;
};

export function parseInterviewFeedback(content = "", { hideIncompleteTag = false } = {}) {
  const text = String(content || "");
  const match = text.match(/<FEEDBACK>\s*([\s\S]*?)\s*<\/FEEDBACK>/i);
  if (match) {
    return {
      mainContent: stripFollowUpPrefix(text.replace(match[0], "")),
      feedbackContent: match[1].replace(/^本题反馈[:：]\s*/u, "").trim(),
    };
  }
  return {
    mainContent: stripFollowUpPrefix(hideIncompleteTag ? trimPartialFeedbackStart(text) : text),
    feedbackContent: "",
  };
}
