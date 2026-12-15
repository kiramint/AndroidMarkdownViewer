import MarkdownIt from 'markdown-it';
import { katex as mathPlugin } from '@mdit/plugin-katex';
import katex from 'katex';
import createDOMPurify from 'dompurify';
import GithubSlugger from 'github-slugger';
import taskLists from 'markdown-it-task-lists';
import alerts from 'markdown-it-github-alerts';
import footnotes from 'markdown-it-footnote';

const mathOptions = { throwOnError: false, trust: false, strict: 'ignore', maxExpand: 500, maxSize: 25 };
const markdown = new MarkdownIt({ html: true, linkify: true })
  .use(mathPlugin, { ...mathOptions, delimiters: 'all', mathFence: true })
  .use(taskLists)
  .use(alerts)
  .use(footnotes);

// GitHub also accepts inline math enclosed in a dollar sign and a backtick on each side.
markdown.inline.ruler.before('math_inline_dollar', 'github_math', (state, silent) => {
  if (!state.src.startsWith('$`', state.pos)) return false;
  const end = state.src.indexOf('`$', state.pos + 2);
  if (end <= state.pos + 2 || end + 2 > state.posMax) return false;
  const expression = state.src.slice(state.pos + 2, end);
  if (expression.includes('\n')) return false;
  if (!silent) state.push('github_math', 'math', 0).content = expression;
  state.pos = end + 2;
  return true;
});
markdown.renderer.rules.github_math = (tokens, index) =>
  katex.renderToString(tokens[index].content, mathOptions);

// Standalone $$ blocks are handled by the math plugin. Inside prose and list labels,
// the same delimiter pair should stay in the surrounding line.
markdown.inline.ruler.before('math_inline_dollar', 'inline_double_dollar', (state, silent) => {
  const { src, pos, posMax } = state;
  if (!src.startsWith('$$', pos) || src[pos - 1] === '$' || src[pos + 2] === '$') return false;

  for (let end = src.indexOf('$$', pos + 2); end !== -1 && end + 2 <= posMax;
    end = src.indexOf('$$', end + 1)) {
    if (src[end - 1] === '$' || src[end + 2] === '$') continue;
    let before = end - 1;
    while (before >= pos + 2 && src[before] === '\\') before--;
    if ((end - before - 1) % 2 !== 0) continue;

    const expression = src.slice(pos + 2, end).trim();
    if (!expression) return false;
    if (!silent) state.push('inline_double_dollar', 'math', 0).content = expression;
    state.pos = end + 2;
    return true;
  }
  return false;
});
markdown.renderer.rules.inline_double_dollar = markdown.renderer.rules.github_math;

const purifier = createDOMPurify(window);
const article = document.querySelector('#document');
const contents = document.querySelector('#contents');
const nav = contents.querySelector('nav');

function decode(bytes) {
  if (bytes[0] === 0xff && bytes[1] === 0xfe) return new TextDecoder('utf-16le').decode(bytes);
  if (bytes[0] === 0xfe && bytes[1] === 0xff) return new TextDecoder('utf-16be').decode(bytes);
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(bytes);
  } catch {
    return new TextDecoder('gb18030').decode(bytes);
  }
}

function makeTableOfContents() {
  const slugger = new GithubSlugger();
  for (const heading of article.querySelectorAll('h1,h2,h3,h4,h5,h6')) {
    const label = heading.cloneNode(true);
    for (const visual of label.querySelectorAll('.katex-html')) visual.remove();
    for (const tex of label.querySelectorAll('.katex')) {
      tex.replaceWith(tex.querySelector('annotation')?.textContent ?? '');
    }
    const title = label.textContent.trim();
    if (!title) continue;
    heading.id = slugger.slug(title);
    const link = document.createElement('a');
    link.textContent = title;
    link.href = '#' + encodeURIComponent(heading.id);
    link.className = 'level-' + heading.tagName.slice(1);
    nav.append(link);
  }
  contents.hidden = !nav.childElementCount;
  nav.addEventListener('click', event => {
    if (event.target.closest('a')) contents.open = false;
  });
}

function render(markdownSource) {
  const rendered = purifier.sanitize(markdown.render(markdownSource), {
    RETURN_DOM_FRAGMENT: true,
    FORBID_TAGS: ['style', 'form', 'iframe', 'object', 'embed', 'video', 'audio', 'source', 'textarea', 'button'],
    FORBID_ATTR: ['referrerpolicy'],
  });
  const root = location.pathname.split('/').slice(0, 3).join('/');
  for (const element of rendered.querySelectorAll('a[href], img[src]')) {
    const attribute = element.tagName === 'A' ? 'href' : 'src';
    const value = element.getAttribute(attribute);
    if (attribute === 'src' && value.startsWith('//')) {
      element.setAttribute(attribute, 'https:' + value);
    } else if (value.startsWith('/') && !value.startsWith('//')) {
      element.setAttribute(attribute, root + value);
    }
  }
  for (const input of rendered.querySelectorAll('input')) {
    if (input.type !== 'checkbox') {
      input.remove();
    } else {
      input.disabled = true;
    }
  }
  for (const element of rendered.querySelectorAll('[style]')) {
    if (element.closest('.katex')) continue;
    element.removeAttribute('style');
  }
  for (const block of rendered.querySelectorAll('table, .katex-display')) {
    const scroll = document.createElement('div');
    scroll.className = block.tagName === 'TABLE' ? 'table-scroll' : 'math-scroll';
    scroll.tabIndex = 0;
    block.replaceWith(scroll);
    scroll.append(block);
  }
  article.textContent = '';
  article.append(rendered);
  makeTableOfContents();
  if (location.hash) {
    try {
      document.getElementById(decodeURIComponent(location.hash.slice(1)))?.scrollIntoView();
    } catch {
      // Leave the document at the top if the fragment has invalid encoding.
    }
  }
}

async function openDocument() {
  try {
    const source = await fetch('/source' + location.pathname.slice('/read'.length));
    if (!source.ok) throw new Error('无法读取这篇 Markdown。请确认文件仍可访问，且大小不超过 8 MiB。');
    render(decode(new Uint8Array(await source.arrayBuffer())));
  } catch (error) {
    const message = document.createElement('p');
    message.className = 'status';
    message.textContent = error instanceof TypeError ? '无法连接到本地文档。' : error.message;
    article.textContent = '';
    article.append(message);
  } finally {
    article.setAttribute('aria-busy', 'false');
  }
}

openDocument();
