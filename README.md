# Editor de Vídeo Studio JS

**Studio JS, por Juliano Santos**

Editor de vídeo para Android feito para ser usado ouvindo, com o TalkBack.
Ele corta, divide e junta trechos com música, e também cria vídeo juntando
uma foto e um áudio, pronto para postar no YouTube e nas redes sociais.
Ele não grava e não tira fotos: você importa os arquivos que já tem no
celular e monta o vídeo.

## Como instalar

Baixe o arquivo `Editor-de-Video-Studio-JS-Android.zip` na página de
lançamentos (Releases) deste repositório, extraia o zip e toque no arquivo
`EditorJS-Android.apk` para instalar. Se o Android pedir permissão para
instalar aplicativos do navegador ou do gerenciador de arquivos, permita.
Dentro do zip também vai um arquivo de texto com os atalhos e a ajuda
completa em português.

## O que ele faz

- Importa vídeo, foto e música; cada arquivo vira um trecho numa lista
- Navega pelo vídeo com controle deslizante que fala o tempo
- Botões de voltar e avançar 30 segundos e 5 segundos, Início e Fim
- Tempo exato digitado, como 01:30, ou só 30 para 30 segundos
- Marca início e fim da seleção, divide no ponto atual e corta ficando
  só com a seleção
- Desfazer para voltar atrás na edição
- Proporção do vídeo final: 16:9, 9:16, 1:1, 4:5 ou Original
- Duplicar trecho e mudar a ordem dos trechos na lista
- Duração da foto quando o trecho é uma foto
- Volume de cada trecho, vídeo ou música, de 0 a 150 por cento, valendo
  na prévia e no vídeo final
- Exporta MP4 com o nome já preenchido com o título original, podendo
  renomear antes; o vídeo pronto fica na pasta Filmes, dentro da pasta
  EditorJS, e o programa anuncia o nome salvo

## Acessibilidade

O programa foi feito para usar com o TalkBack e fica em silêncio: ele só
fala nas suas ações, uma vez por ação, e nos avisos importantes, como o
andamento da exportação de 10 em 10 por cento. Vídeo pausado ou tocando
não fica falando a posição sem parar. Todos os botões e campos têm nome
para o leitor de tela.

Se algo der errado, o programa não fecha calado: ele anuncia o motivo em
português e mostra um botão Copiar erro para enviar o detalhe.

## Atalhos com teclado físico

- Alt+A: avança 5 segundos
- Alt+R: retrocede 5 segundos
- Alt+J: avança 30 segundos
- Alt+H: retrocede 30 segundos
- D: divide aqui
- C: corta, ficando só com a seleção
- Enter: toca e para
- Espaço: seleciona tudo
- Alt+I: marca início
- Alt+F: marca fim
- Alt+P: muda a proporção
- Alt+V: aumenta o volume do trecho
- Alt+Shift+V: diminui o volume do trecho
- Ctrl+O: importa arquivos
- Ctrl+E: exporta o vídeo
- Ctrl+Z: desfaz
- Ctrl+Home: vai para o começo
- Ctrl+End: vai para o final

## Para compilar

Projeto Android em Kotlin, pacote `com.studiojs.editorjs`, Android 8.0
(API 26) ou mais novo. Abra a pasta no Android Studio ou compile com o
Gradle 8.7 e o Android Gradle Plugin 8.5.2.

## Licença

Este programa é distribuído sob a licença Apache 2.0. Veja o arquivo
LICENSE.

Studio JS, por Juliano Santos.
